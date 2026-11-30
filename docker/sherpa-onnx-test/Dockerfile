FROM python:3.11-slim

RUN apt-get update && apt-get install -y --no-install-recommends libgomp1 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY docker/sherpa-onnx-test/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY docker/sherpa-onnx-test/prepare_model.py .
ARG ASR_MODEL=nemotron-multilingual
ENV ASR_MODEL=${ASR_MODEL}
RUN python prepare_model.py /models "$ASR_MODEL"
COPY docker/sherpa-onnx-test/server.py .
COPY browser-STT-TTS/vosk.html .
ENV PYTHONUNBUFFERED=1
USER 65534:65534
EXPOSE 6006
CMD ["python", "server.py"]
