/*
 * Copyright (C) 2016 Andrew Comminos <andrew@comminos.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.preference;

import android.os.Bundle;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import se.lublin.mumla.R;
import se.lublin.mumla.Settings;
import se.lublin.mumla.app.BaseClarityActivity;
import se.lublin.mumla.db.DatabaseCertificate;

/**
 * Created by andrew on 12/01/16.
 */
public class CertificateGenerateActivity extends BaseClarityActivity {
    private MumlaCertificateGenerateTask mTask;
    private AlertDialog mCompletionDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (savedInstanceState != null) {
            return;
        }

        mTask = new MumlaCertificateGenerateTask(this) {
            @Override
            protected void onPostExecute(DatabaseCertificate result) {
                super.onPostExecute(result);
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (result == null) {
                    finish();
                    return;
                }

                Settings settings = Settings.getInstance(CertificateGenerateActivity.this);
                settings.setDefaultCertificateId(result.getId());
                showCompletionDialog(result);
            }
        };
        mTask.execute();
    }

    @Override
    protected void onDestroy() {
        if (mTask != null) {
            mTask.dismissDialogSafely();
            mTask = null;
        }
        if (mCompletionDialog != null && mCompletionDialog.isShowing()) {
            mCompletionDialog.setOnDismissListener(null);
            mCompletionDialog.dismiss();
        }
        mCompletionDialog = null;
        super.onDestroy();
    }

    private void showCompletionDialog(DatabaseCertificate result) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        mCompletionDialog = new MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.generateCertSuccess, result.getName()))
                .setPositiveButton(android.R.string.ok, null)
                .setOnDismissListener(dialog -> finish())
                .show();
    }
}
