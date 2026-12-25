FROM python:3.11.14-slim-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends libgomp1 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY voices.py .
ARG TTS_ENGINE=piper
ENV TTS_ENGINE=${TTS_ENGINE}
RUN python -B voices.py /models "$TTS_ENGINE" && chmod -R a+rX /models
COPY server.py speech_plan.py test_server.py .
RUN chmod 0644 *.py
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
USER 65534:65534
# Exercise the real voices and the HTTP contract as the runtime user.
RUN python -m unittest -v test_server
ARG TTS_PORT=6016
ENV TTS_PORT=${TTS_PORT}
EXPOSE ${TTS_PORT}
CMD ["python", "server.py"]
