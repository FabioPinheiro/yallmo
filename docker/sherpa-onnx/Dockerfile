FROM python:3.11.14-slim-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends libgomp1 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY prepare_model.py unified.py .
ARG ASR_MODEL=nemotron-unified-offline
ENV ASR_MODEL=${ASR_MODEL}
RUN python prepare_model.py /models "$ASR_MODEL"
COPY server.py .
# Local build contexts can supply owner-only source files. Keep code root-owned.
RUN chmod 0644 server.py unified.py
ENV PYTHONUNBUFFERED=1
USER 65534:65534
# Check runtime imports without loading the model.
RUN python -B -c "import server"
EXPOSE 6006
CMD ["python", "server.py"]
