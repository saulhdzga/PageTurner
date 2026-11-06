FROM ubuntu:24.04

ENV DEBIAN_FRONTEND=noninteractive
ENV VOICE_DIR=/voices
# One voice per supported language; generate.py picks from the EPUB metadata.
# Two medium voices cost ~130 MB in the image and save narrating a Spanish
# book with an English phonemizer.
ENV VOICE_NAMES="en_US-lessac-medium es_ES-davefx-medium es_MX-claude-high"

RUN apt-get update \
 && apt-get install -y --no-install-recommends \
        python3 \
        python3-venv \
        ffmpeg \
        ca-certificates \
 && rm -rf /var/lib/apt/lists/*

# Ubuntu 24.04 marks the system Python as externally managed (PEP 668), so pip
# installs into a venv rather than touching /usr/lib/python3.
RUN python3 -m venv /venv
ENV PATH="/venv/bin:${PATH}"

COPY requirements.txt /app/requirements.txt
RUN pip install --no-cache-dir -r /app/requirements.txt

# Fetch the voices at build time: the run container then needs no network, and a
# missing voice becomes a build failure instead of a runtime surprise.
RUN for name in ${VOICE_NAMES}; do \
        python -m piper.download_voices "${name}" --data-dir "${VOICE_DIR}"; \
    done \
 && for name in ${VOICE_NAMES}; do \
        test -f "${VOICE_DIR}/${name}.onnx"; \
        test -f "${VOICE_DIR}/${name}.onnx.json"; \
    done

COPY . /app
WORKDIR /app

ENTRYPOINT ["python", "/app/generate.py"]
