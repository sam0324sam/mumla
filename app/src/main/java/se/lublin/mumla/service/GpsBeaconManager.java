package se.lublin.mumla.service;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import se.lublin.humla.model.IUser;
import se.lublin.mumla.Settings;

/**
 * Lightweight, low-power GPS beacon uploader for ski walkie-talkies.
 *
 * Architecture (decoupled from Mumble voice chat):
 * 1. Samples GPS (with Network fallback) at adaptive intervals:
 *    - 5 min while moving / skiing
 *    - 10 min when stationary outdoors
 *    - 15-30 min on low battery or stationary Wi-Fi
 * 2. Persists up to 30 unsent track points in SharedPreferences so 4G dead zones on
 *    chairlifts never lose full-day ski tracks.
 * 3. HTTP POSTs batched JSON points directly to <hubUrl>/gps with X-Mumla-Token so
 *    phones can view live markers + full-day tracks on <hubUrl>/map.
 */
public class GpsBeaconManager {
    private static final String TAG = "GpsBeaconManager";

    public static final long BEACON_INTERVAL_MS = 60 * 1000L;
    public static final long STATIONARY_OUTDOOR_INTERVAL_MS = 5 * 60 * 1000L;
    public static final long STATIONARY_WIFI_DEEP_INTERVAL_MS = 30 * 60 * 1000L;
    public static final long LOW_BATTERY_INTERVAL_MS = 15 * 60 * 1000L;
    public static final long CRITICAL_BATTERY_INTERVAL_MS = 30 * 60 * 1000L;
    public static final long COLD_BACKOFF_STEP_MS = 5 * 60 * 1000L;
    public static final long MAX_COLD_BACKOFF_INTERVAL_MS = 15 * 60 * 1000L;
    public static final long XTRA_INJECTION_INTERVAL_MS = 6 * 3600 * 1000L;
    public static final long EPHEMERIS_STALE_MS = 2 * 3600 * 1000L;
    public static final long INITIAL_DELAY_MS = 15 * 1000L;
    public static final long WIFI_LOST_RETRY_DELAY_MS = 10 * 1000L;
    public static final long PTT_WAKE_COOLDOWN_MS = 2 * 60 * 1000L;
    public static final long GPS_FIX_TIMEOUT_MS = 45 * 1000L;
    public static final long GPS_COLD_FIX_TIMEOUT_MS = 90 * 1000L;
    public static final long GPS_OUTDOOR_EXTEND_MS = 90 * 1000L;
    private static final int OUTDOOR_SKY_MIN_SATS = 4;
    private static final float OUTDOOR_SKY_MIN_CN0 = 25.0f;
    private static final float STATIONARY_DISTANCE_METERS = 30.0f;
    private static final int MAX_PENDING_QUEUE = 30;
    private static final String MASKED_BSSID = "02:00:00:00:00:00";

    private static final String PREFS_NAME = "mumla_gps_beacon_prefs";
    private static final String KEY_PENDING_QUEUE = "pending_gps_points_v2";

    private static volatile GpsBeaconManager sInstance;

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final Handler mMainHandler;
    private final ScheduledExecutorService mExecutor;

    private final Object mQueueLock = new Object();
    private final List<JSONObject> mPendingQueue = new ArrayList<>();

    private MumlaService mService;
    private boolean mStarted = false;

    private Location mLastAccurateLocation;
    private long mLastGpsFixElapsedMs = 0L;
    private int mConsecutiveColdFailures = 0;
    private long mLastXtraInjectionMs = 0L;
    private long mLastPttWakeElapsedMs = 0L;
    private boolean mOutdoorStationary = false;
    private boolean mWifiStationary = false;
    private volatile boolean mHadWifi = false;

    private volatile int mLatestBatteryPercent = 100;
    private volatile boolean mLatestIsCharging = false;
    private volatile int mLastReportedBatteryPercent = -1;
    private volatile boolean mLastReportedIsCharging = false;

    private volatile boolean mFixInProgress = false;
    private boolean mFixExtended = false;
    private LocationListener mActiveListener;
    private Location mActiveNetworkFix;
    private Location mActiveCoarseGpsFix;
    private Runnable mFixTimeoutRunnable;
    private PowerManager.WakeLock mFixWakeLock;
    private Object mGnssStatusCallback; // GnssStatus.Callback on API 24+
    private int mPeakVisibleSats = 0;
    private int mPeakUsedSats = 0;
    private int mPeakSignalSats = 0;
    private int mPeakEphSats = 0;
    private float mPeakMaxCn0 = 0f;
    private ConnectivityManager.NetworkCallback mWifiNetworkCallback;
    private ConnectivityManager.NetworkCallback mInternetNetworkCallback;

    private final Runnable mWifiLostRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mStarted || isWifiConnected()) return;
            mHadWifi = false;
            Log.i(TAG, "Wi-Fi lost for 10s (likely moved outdoors); resetting backoff and triggering GPS fix.");
            mConsecutiveColdFailures = 0;
            mWifiStationary = false;
            if (isEphemerisStale()) {
                mLastXtraInjectionMs = 0L;
            }
            mMainHandler.removeCallbacks(mPeriodicBeaconRunnable);
            mMainHandler.post(mPeriodicBeaconRunnable);
        }
    };

    private final Runnable mPeriodicBeaconRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mStarted) return;
            performLocationSample(false, null);
            long nextIntervalMs = computeNextBeaconIntervalMs();
            Log.i(TAG, "Next GPS sample scheduled in " + (nextIntervalMs / 60000L) + "m.");
            mMainHandler.postDelayed(this, nextIntervalMs);
        }
    };

    public static GpsBeaconManager getInstance(Context context) {
        if (sInstance == null) {
            synchronized (GpsBeaconManager.class) {
                if (sInstance == null) {
                    sInstance = new GpsBeaconManager(context.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    private GpsBeaconManager(Context context) {
        mContext = context;
        mPrefs = mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        mMainHandler = new Handler(Looper.getMainLooper());
        mExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "GpsBeaconWorker");
            t.setDaemon(true);
            return t;
        });
        loadPendingQueue();
    }

    public synchronized void start(MumlaService service) {
        mService = service;
        if (mStarted) {
            return;
        }
        mStarted = true;
        mHadWifi = isWifiConnected();
        registerNetworkCallbacks();
        Log.i(TAG, "GpsBeaconManager started (HTTP Hub mode, queued=" + mPendingQueue.size() + ", wifi=" + mHadWifi + ")");
        mMainHandler.removeCallbacks(mPeriodicBeaconRunnable);
        mMainHandler.postDelayed(mPeriodicBeaconRunnable, INITIAL_DELAY_MS);
        flushPendingQueueAsync();
    }

    public synchronized void stop() {
        if (!mStarted) return;
        mStarted = false;
        unregisterNetworkCallbacks();
        mMainHandler.removeCallbacksAndMessages(null);
        cancelActiveFix();
        mService = null;
        Log.i(TAG, "GpsBeaconManager stopped.");
    }

    private void registerNetworkCallbacks() {
        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;

            NetworkRequest wifiReq = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            mWifiNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    mHadWifi = true;
                    mMainHandler.removeCallbacks(mWifiLostRunnable);
                    mMainHandler.post(() -> {
                        if (!mStarted) return;
                        mWifiStationary = true;
                        if (mFixInProgress) {
                            Log.i(TAG, "Wi-Fi connected; cancelling active GPS fix.");
                            cancelActiveFix();
                        }
                    });
                }

                @Override
                public void onLost(Network network) {
                    if (!mStarted || !mHadWifi) return;
                    mMainHandler.removeCallbacks(mWifiLostRunnable);
                    mMainHandler.postDelayed(mWifiLostRunnable, WIFI_LOST_RETRY_DELAY_MS);
                }
            };
            cm.registerNetworkCallback(wifiReq, mWifiNetworkCallback);

            NetworkRequest internetReq = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            mInternetNetworkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    if (!mStarted) return;
                    boolean hasPending;
                    synchronized (mQueueLock) {
                        hasPending = !mPendingQueue.isEmpty();
                    }
                    if (hasPending) {
                        flushPendingQueueAsync();
                    }
                }
            };
            cm.registerNetworkCallback(internetReq, mInternetNetworkCallback);
        } catch (Exception e) {
            Log.w(TAG, "Failed to register network callbacks: " + e.getMessage());
        }
    }

    private void unregisterNetworkCallbacks() {
        ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (mWifiNetworkCallback != null) {
            try {
                if (cm != null) cm.unregisterNetworkCallback(mWifiNetworkCallback);
            } catch (Exception ignored) {}
            mWifiNetworkCallback = null;
        }
        if (mInternetNetworkCallback != null) {
            try {
                if (cm != null) cm.unregisterNetworkCallback(mInternetNetworkCallback);
            } catch (Exception ignored) {}
            mInternetNetworkCallback = null;
        }
    }

    private boolean isEphemerisStale() {
        return mLastAccurateLocation == null
                || mLastGpsFixElapsedMs == 0L
                || (SystemClock.elapsedRealtime() - mLastGpsFixElapsedMs) >= EPHEMERIS_STALE_MS;
    }

    private boolean isWifiConnected() {
        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            for (Network net : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps != null
                        && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return getCurrentWifiBssid() != null;
    }

    public void onServerSynchronized() {
        flushPendingQueueAsync();
    }

    public void updateBatteryStatus(int percent, boolean isCharging) {
        mLatestBatteryPercent = percent;
        mLatestIsCharging = isCharging;
    }

    public void triggerImmediateBeacon(String reasonTag) {
        if (!mStarted) return;
        Log.i(TAG, "Immediate GPS beacon requested: " + reasonTag);
        mMainHandler.post(() -> performLocationSample(true, reasonTag));
    }

    /**
     * If GPS is currently in indoor/cold-failure backoff on 4G, a PTT transmission
     * signals the user is actively operating the walkie-talkie: reset backoff and
     * immediately attempt a GPS fix (throttled by a 2-minute cooldown).
     */
    public void onPttActivity() {
        if (!mStarted) return;
        mMainHandler.post(() -> {
            if (!mStarted || mFixInProgress || mConsecutiveColdFailures <= 0) return;
            if (isWifiConnected()) return;
            long now = SystemClock.elapsedRealtime();
            if (mLastPttWakeElapsedMs > 0L && (now - mLastPttWakeElapsedMs) < PTT_WAKE_COOLDOWN_MS) {
                return;
            }
            mLastPttWakeElapsedMs = now;
            Log.i(TAG, "PTT activity during GPS backoff (coldFailures=" + mConsecutiveColdFailures
                    + "); resetting backoff and starting GPS fix immediately.");
            mConsecutiveColdFailures = 0;
            if (isEphemerisStale()) {
                mLastXtraInjectionMs = 0L;
            }
            mMainHandler.removeCallbacks(mPeriodicBeaconRunnable);
            mMainHandler.post(mPeriodicBeaconRunnable);
        });
    }

    public String getConnectedUserName() {
        try {
            if (mService != null && mService.isConnected()) {
                IUser self = mService.HumlaSession().getSessionUser();
                if (self != null && self.getName() != null && !self.getName().trim().isEmpty()) {
                    return self.getName().trim();
                }
            }
        } catch (Exception ignored) {}
        try {
            if (mService != null && mService.getTargetServer() != null) {
                String u = mService.getTargetServer().getUsername();
                if (u != null && !u.trim().isEmpty()) return u.trim();
            }
        } catch (Exception ignored) {}
        String def = Settings.getInstance(mContext).getDefaultUsername();
        return (def != null && !def.trim().isEmpty()) ? def.trim() : "WalkieTalkie";
    }

    private long computeNextBeaconIntervalMs() {
        if (!mLatestIsCharging) {
            if (mLatestBatteryPercent <= 10) return CRITICAL_BATTERY_INTERVAL_MS;
            if (mLatestBatteryPercent <= 20) return LOW_BATTERY_INTERVAL_MS;
        }
        if (mWifiStationary) {
            return STATIONARY_WIFI_DEEP_INTERVAL_MS;
        }
        if (mConsecutiveColdFailures > 0) {
            return Math.min(COLD_BACKOFF_STEP_MS * mConsecutiveColdFailures, MAX_COLD_BACKOFF_INTERVAL_MS);
        }
        if (mOutdoorStationary) {
            return STATIONARY_OUTDOOR_INTERVAL_MS;
        }
        return BEACON_INTERVAL_MS;
    }

    private boolean hasLocationPermission() {
        return ContextCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private String getCurrentWifiBssid() {
        try {
            WifiManager wm = (WifiManager) mContext.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled()) return null;
            WifiInfo info = wm.getConnectionInfo();
            if (info == null) return null;
            String bssid = info.getBSSID();
            if (bssid == null || bssid.isEmpty() || MASKED_BSSID.equals(bssid)) return null;
            return bssid;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressLint("MissingPermission")
    private void performLocationSample(boolean forceImmediate, String reasonTag) {
        if (!hasLocationPermission()) {
            Log.w(TAG, "Location permission missing; skipping GPS sample.");
            return;
        }

        // Never wake hardware GPS while connected to Wi-Fi
        if (isWifiConnected()) {
            mWifiStationary = true;
            if (mLastAccurateLocation != null) {
                enqueueAndUpload(mLastAccurateLocation, "Wi-Fi靜止", reasonTag);
            } else {
                Log.i(TAG, "Wi-Fi connected; skipping GPS search.");
            }
            return;
        }
        mWifiStationary = false;

        if (mFixInProgress) {
            return;
        }

        LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;

        boolean gpsEnabled = false;
        boolean netEnabled = false;
        try { gpsEnabled = lm.isProviderEnabled(LocationManager.GPS_PROVIDER); } catch (Exception ignored) {}
        try { netEnabled = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER); } catch (Exception ignored) {}

        if (!gpsEnabled && !netEnabled) {
            Log.w(TAG, "Both GPS and Network providers disabled; checking lastKnown fallback.");
            Location last = getBestLastKnownLocation(lm);
            if (last != null) {
                enqueueAndUpload(last, "快取定位", reasonTag);
            }
            return;
        }

        mFixInProgress = true;
        mFixExtended = false;
        mActiveNetworkFix = null;
        mActiveCoarseGpsFix = null;
        mPeakVisibleSats = 0;
        mPeakUsedSats = 0;
        mPeakSignalSats = 0;
        mPeakEphSats = 0;
        mPeakMaxCn0 = 0f;

        boolean staleEphemeris = isEphemerisStale();
        long timeoutMs = staleEphemeris ? GPS_COLD_FIX_TIMEOUT_MS : GPS_FIX_TIMEOUT_MS;

        Log.i(TAG, "Starting location fix (gps=" + gpsEnabled + ", net=" + netEnabled
                + ", wifi=false, stale=" + staleEphemeris
                + ", timeout=" + (timeoutMs / 1000L) + "s, coldFailures=" + mConsecutiveColdFailures + ")");

        acquireFixWakeLock(timeoutMs + 10_000L);

        mActiveListener = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc == null) return;
                if (LocationManager.GPS_PROVIDER.equals(loc.getProvider())) {
                    if (loc.hasAccuracy() && loc.getAccuracy() > 120f) {
                        if (mActiveCoarseGpsFix == null || loc.getAccuracy() < mActiveCoarseGpsFix.getAccuracy()) {
                            mActiveCoarseGpsFix = loc;
                        }
                        return;
                    }
                    onFixResolved(loc, "GPS", reasonTag);
                } else {
                    mActiveNetworkFix = loc;
                }
            }

            @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
            @Override public void onProviderEnabled(String provider) {}
            @Override public void onProviderDisabled(String provider) {}
        };

        try {
            if (gpsEnabled) {
                long nowMs = System.currentTimeMillis();
                if (nowMs - mLastXtraInjectionMs >= XTRA_INJECTION_INTERVAL_MS) {
                    mLastXtraInjectionMs = nowMs;
                    try {
                        lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_time_injection", null);
                        lm.sendExtraCommand(LocationManager.GPS_PROVIDER, "force_xtra_injection", null);
                        Log.i(TAG, "Triggered GPS XTRA & time injection.");
                    } catch (Exception e) {
                        Log.w(TAG, "XTRA/time injection failed: " + e.getMessage());
                    }
                }
                registerGnssStatusMonitor(lm);
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, mActiveListener, Looper.getMainLooper());
            }
            if (netEnabled) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, mActiveListener, Looper.getMainLooper());
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to request location updates: " + e.getMessage());
            cancelActiveFix();
            return;
        }

        mFixTimeoutRunnable = () -> {
            if (!mFixInProgress) return;
            // Dynamic open-sky extension: if clearly outdoors with strong satellite signals, extend once by 90s
            if (!mFixExtended && mPeakSignalSats >= OUTDOOR_SKY_MIN_SATS && mPeakMaxCn0 >= OUTDOOR_SKY_MIN_CN0) {
                mFixExtended = true;
                Log.i(TAG, "Outdoor sky detected (sig=" + mPeakSignalSats + ", maxCn0=" + Math.round(mPeakMaxCn0)
                        + ", eph=" + mPeakEphSats + "); extending GPS fix by " + (GPS_OUTDOOR_EXTEND_MS / 1000L) + "s.");
                acquireFixWakeLock(GPS_OUTDOOR_EXTEND_MS + 10_000L);
                mMainHandler.postDelayed(mFixTimeoutRunnable, GPS_OUTDOOR_EXTEND_MS);
                return;
            }
            if (mActiveCoarseGpsFix != null) {
                onFixResolved(mActiveCoarseGpsFix, "GPS粗略", reasonTag);
            } else if (mActiveNetworkFix != null) {
                mConsecutiveColdFailures++;
                onFixResolved(mActiveNetworkFix, "網路定位", reasonTag);
            } else {
                mConsecutiveColdFailures++;
                Location fallback = getBestLastKnownLocation(lm);
                if (fallback != null) {
                    onFixResolved(fallback, "最後已知", reasonTag);
                } else {
                    Log.w(TAG, "GPS fix timed out with no fallback (coldFailures=" + mConsecutiveColdFailures
                            + ", sats=" + mPeakUsedSats + "/" + mPeakVisibleSats
                            + ", sig=" + mPeakSignalSats + ", maxCn0=" + Math.round(mPeakMaxCn0)
                            + ", eph=" + mPeakEphSats + ")");
                    cancelActiveFix();
                }
            }
        };
        mMainHandler.postDelayed(mFixTimeoutRunnable, timeoutMs);
    }

    private void acquireFixWakeLock(long maxDurationMs) {
        releaseFixWakeLock();
        try {
            PowerManager pm = (PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                mFixWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mumla:GpsBeaconFix");
                mFixWakeLock.setReferenceCounted(false);
                mFixWakeLock.acquire(maxDurationMs);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to acquire GPS WakeLock: " + e.getMessage());
        }
    }

    private void releaseFixWakeLock() {
        if (mFixWakeLock != null) {
            try {
                if (mFixWakeLock.isHeld()) {
                    mFixWakeLock.release();
                }
            } catch (Exception ignored) {}
            mFixWakeLock = null;
        }
    }

    @SuppressLint("MissingPermission")
    private void registerGnssStatusMonitor(LocationManager lm) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            GnssStatus.Callback cb = new GnssStatus.Callback() {
                @Override
                public void onSatelliteStatusChanged(GnssStatus status) {
                    int count = status.getSatelliteCount();
                    int used = 0;
                    int sig = 0;
                    int eph = 0;
                    float maxCn0 = 0f;
                    for (int i = 0; i < count; i++) {
                        if (status.usedInFix(i)) used++;
                        if (status.hasEphemerisData(i)) eph++;
                        float cn0 = status.getCn0DbHz(i);
                        if (cn0 > 0f) {
                            sig++;
                            if (cn0 > maxCn0) maxCn0 = cn0;
                        }
                    }
                    if (count > mPeakVisibleSats) mPeakVisibleSats = count;
                    if (used > mPeakUsedSats) mPeakUsedSats = used;
                    if (sig > mPeakSignalSats) mPeakSignalSats = sig;
                    if (eph > mPeakEphSats) mPeakEphSats = eph;
                    if (maxCn0 > mPeakMaxCn0) mPeakMaxCn0 = maxCn0;
                }
            };
            lm.registerGnssStatusCallback(cb, mMainHandler);
            mGnssStatusCallback = cb;
        } catch (Exception ignored) {}
    }

    private void unregisterGnssStatusMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || mGnssStatusCallback == null) return;
        try {
            LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) {
                lm.unregisterGnssStatusCallback((GnssStatus.Callback) mGnssStatusCallback);
            }
        } catch (Exception ignored) {}
        mGnssStatusCallback = null;
    }

    private void onFixResolved(Location loc, String sourceTag, String reasonTag) {
        boolean wasColdBackoff = (mConsecutiveColdFailures > 0);
        int usedSats = mPeakUsedSats;
        int visibleSats = mPeakVisibleSats;
        int sigSats = mPeakSignalSats;
        int ephSats = mPeakEphSats;
        int maxCn0 = Math.round(mPeakMaxCn0);
        cancelActiveFix();
        Log.i(TAG, "Location resolved via " + sourceTag
                + " (acc=" + (loc.hasAccuracy() ? Math.round(loc.getAccuracy()) + "m" : "n/a")
                + ", sats=" + usedSats + "/" + visibleSats
                + ", sig=" + sigSats + ", maxCn0=" + maxCn0 + ", eph=" + ephSats + ")");
        if ("GPS".equals(sourceTag) || "GPS粗略".equals(sourceTag)) {
            mConsecutiveColdFailures = 0;
            if (mLastAccurateLocation != null) {
                float dist = mLastAccurateLocation.distanceTo(loc);
                mOutdoorStationary = dist < STATIONARY_DISTANCE_METERS;
            } else {
                mOutdoorStationary = false;
            }
            mLastAccurateLocation = new Location(loc);
            mLastGpsFixElapsedMs = SystemClock.elapsedRealtime();
            if (wasColdBackoff && mStarted) {
                long nextIntervalMs = computeNextBeaconIntervalMs();
                Log.i(TAG, "Recovered from cold backoff; rescheduling next GPS sample in " + (nextIntervalMs / 60000L) + "m.");
                mMainHandler.removeCallbacks(mPeriodicBeaconRunnable);
                mMainHandler.postDelayed(mPeriodicBeaconRunnable, nextIntervalMs);
            }
        }
        enqueueAndUpload(loc, sourceTag, reasonTag);
    }

    private void cancelActiveFix() {
        mFixInProgress = false;
        if (mFixTimeoutRunnable != null) {
            mMainHandler.removeCallbacks(mFixTimeoutRunnable);
            mFixTimeoutRunnable = null;
        }
        unregisterGnssStatusMonitor();
        if (mActiveListener != null) {
            try {
                LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
                if (lm != null) lm.removeUpdates(mActiveListener);
            } catch (Exception ignored) {}
            mActiveListener = null;
        }
        mActiveNetworkFix = null;
        mActiveCoarseGpsFix = null;
        releaseFixWakeLock();
    }

    @SuppressLint("MissingPermission")
    private Location getBestLastKnownLocation(LocationManager lm) {
        Location best = null;
        for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
            try {
                Location cand = lm.getLastKnownLocation(p);
                if (cand != null && (best == null || cand.getTime() > best.getTime())) {
                    best = cand;
                }
            } catch (Exception ignored) {}
        }
        return best;
    }

    private void enqueueAndUpload(Location loc, String sourceTag, String reasonTag) {
        JSONObject point = new JSONObject();
        try {
            point.put("user", getConnectedUserName());
            point.put("lat", loc.getLatitude());
            point.put("lng", loc.getLongitude());
            point.put("ts", System.currentTimeMillis());
            point.put("bat", mLatestBatteryPercent);
            point.put("charging", mLatestIsCharging);
            point.put("src", sourceTag);
            if (loc.hasAltitude()) point.put("alt", loc.getAltitude());
            if (loc.hasAccuracy()) point.put("acc", loc.getAccuracy());
            if (reasonTag != null && !reasonTag.isEmpty()) point.put("note", reasonTag);
        } catch (Exception e) {
            return;
        }

        mLastReportedBatteryPercent = mLatestBatteryPercent;
        mLastReportedIsCharging = mLatestIsCharging;

        synchronized (mQueueLock) {
            mPendingQueue.add(point);
            while (mPendingQueue.size() > MAX_PENDING_QUEUE) {
                mPendingQueue.remove(0);
            }
            savePendingQueueLocked();
        }
        flushPendingQueueAsync();
    }

    private void flushPendingQueueAsync() {
        mExecutor.execute(this::flushPendingQueueSync);
    }

    private void flushPendingQueueSync() {
        List<JSONObject> batch;
        synchronized (mQueueLock) {
            if (mPendingQueue.isEmpty()) return;
            batch = new ArrayList<>(mPendingQueue);
        }

        Settings settings = Settings.getInstance(mContext);
        String hubUrl = settings.getHubUrl();
        if (hubUrl == null || hubUrl.trim().isEmpty()) {
            Log.w(TAG, "Hub URL not configured; keeping " + batch.size() + " GPS point(s) queued.");
            return;
        }
        String endpoint = hubUrl.trim().replaceAll("/+$", "") + "/gps";
        String token = settings.getHubToken();

        HttpURLConnection conn = null;
        try {
            JSONArray arr = new JSONArray();
            for (JSONObject p : batch) arr.put(p);
            byte[] body = arr.toString().getBytes(StandardCharsets.UTF_8);

            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(12000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (token != null && !token.trim().isEmpty()) {
                conn.setRequestProperty("X-Mumla-Token", token.trim());
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body);
            }

            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                synchronized (mQueueLock) {
                    mPendingQueue.removeAll(batch);
                    savePendingQueueLocked();
                }
                Log.i(TAG, "Uploaded " + batch.size() + " GPS point(s) to " + endpoint + " (HTTP " + code + ")");
            } else {
                Log.w(TAG, "GPS upload HTTP " + code + " to " + endpoint + "; will retry later.");
            }
        } catch (Exception e) {
            Log.w(TAG, "GPS upload failed (offline?): " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void loadPendingQueue() {
        synchronized (mQueueLock) {
            mPendingQueue.clear();
            String raw = mPrefs.getString(KEY_PENDING_QUEUE, null);
            if (raw == null || raw.isEmpty()) return;
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj != null) mPendingQueue.add(obj);
                }
            } catch (Exception ignored) {}
        }
    }

    private void savePendingQueueLocked() {
        JSONArray arr = new JSONArray();
        for (JSONObject p : mPendingQueue) arr.put(p);
        mPrefs.edit().putString(KEY_PENDING_QUEUE, arr.toString()).apply();
    }
}
