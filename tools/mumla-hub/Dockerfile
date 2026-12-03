FROM python:3.12-alpine

RUN addgroup -g 10001 -S mumla && adduser -u 10001 -S -G mumla -H -D mumla \
    && mkdir -p /app /data \
    && chown -R mumla:mumla /app /data

WORKDIR /app
COPY --chown=mumla:mumla server.py /app/server.py

ENV PYTHONUNBUFFERED=1 \
    PORT=8088 \
    DATA_DIR=/data

VOLUME ["/data"]
EXPOSE 8088

USER mumla

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
    CMD python3 -c "import os, urllib.request; urllib.request.urlopen('http://127.0.0.1:' + os.environ.get('PORT', '8088') + '/health', timeout=3)" || exit 1

CMD ["python3", "/app/server.py"]
