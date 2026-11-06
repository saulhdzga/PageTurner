# Runtime image for --engine qwen.
#
# This engine runs on the laptop, not the lab: it needs CUDA, which the lab
# does not have. The image itself only supplies what the venv does not:
#   * Python 3.12 at /usr/local/bin/python3.12, which is the interpreter the
#     mounted venv's shebangs point at (python:3.12-slim provides it);
#   * ffmpeg, used to normalise the reference and to mux the M4B.
# torch, transformers and qwen-tts come from the host venv mounted at
# /work/venv_qwen, so they are not installed here: the CUDA wheel is large and
# tied to the host driver.
FROM python:3.12-slim

RUN apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg \
 && rm -rf /var/lib/apt/lists/*

WORKDIR /app
