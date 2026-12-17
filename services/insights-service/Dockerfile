# syntax=docker/dockerfile:1
FROM python:3.13-slim-trixie AS build
COPY --from=ghcr.io/astral-sh/uv:0.11 /uv /usr/local/bin/uv
ENV UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy UV_PYTHON_DOWNLOADS=never
WORKDIR /app
COPY pyproject.toml uv.lock ./
# --no-build installs dependencies from prebuilt wheels only, so no third-party setup script runs
# while the image is built; every locked dependency publishes a wheel for this platform.
RUN uv sync --locked --no-dev --no-install-project --no-build
COPY src ./src
# The service itself is the one package built from source, by uv's own build backend; its wheel
# is then installed with --no-build like everything else.
RUN uv build --wheel --out-dir /tmp/dist \
    && uv pip install --no-deps --no-build /tmp/dist/*.whl

FROM python:3.13-slim-trixie
# The runtime needs neither pip nor setuptools; removing them shrinks the attack surface.
# Apply Debian security fixes published after the base image was built. CI passes the
# date as SECURITY_REFRESH, so a cached layer never keeps fixes out for more than a day.
ARG SECURITY_REFRESH=local
RUN echo "security fixes as of ${SECURITY_REFRESH}" \
    && apt-get update \
    && apt-get upgrade -y --no-install-recommends \
    && rm -rf /var/lib/apt/lists/* \
    && python -m pip uninstall --yes --root-user-action=ignore pip setuptools \
    && groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
COPY --from=build --chown=app:app /app/.venv /app/.venv
ENV PATH="/app/.venv/bin:$PATH" PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 \
    LISTEN_HOST=0.0.0.0 LISTEN_PORT=8085
USER 10001:10001
EXPOSE 8085
ENTRYPOINT ["insights-service"]
