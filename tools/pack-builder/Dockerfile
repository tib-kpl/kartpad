# Build KartPad's Android game pack on Linux, from your own disc, in a container.
# The disc is mounted read-only and nothing leaves the machine. See build.sh.
FROM ubuntu:24.04
ENV DEBIAN_FRONTEND=noninteractive
RUN apt-get update && apt-get install -y --no-install-recommends \
      ca-certificates curl git unzip xz-utils python3 python3-pip cmake ninja-build \
      build-essential pkg-config libssl-dev openjdk-17-jre-headless dotnet-sdk-8.0 \
    && rm -rf /var/lib/apt/lists/*
# nodtool extracts Wii/GameCube disc images (the Rust crate pinned by the builder).
ENV RUSTUP_HOME=/opt/rustup CARGO_HOME=/opt/cargo PATH=/opt/cargo/bin:$PATH
RUN curl -fsSL https://sh.rustup.rs | sh -s -- -y --profile minimal \
    && cargo install nodtool --version 2.0.0-alpha.9 --locked
# The pinned Android NDK, as the repo's toolchain file names it.
ARG CMDLINE_TOOLS=15641748
ARG NDK=29.0.14206865
ENV ANDROID_SDK_ROOT=/opt/android-sdk ANDROID_HOME=/opt/android-sdk
RUN mkdir -p /opt/android-sdk/cmdline-tools \
    && curl -fsSL -o /tmp/cmdline.zip https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS}_latest.zip \
    && unzip -q /tmp/cmdline.zip -d /opt/android-sdk/cmdline-tools && mv /opt/android-sdk/cmdline-tools/cmdline-tools /opt/android-sdk/cmdline-tools/latest \
    && rm /tmp/cmdline.zip \
    && (yes | /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager --licenses >/dev/null || true) \
    && /opt/android-sdk/cmdline-tools/latest/bin/sdkmanager "ndk;${NDK}"
ENV ANDROID_NDK_ROOT=/opt/android-sdk/ndk/${NDK}
WORKDIR /build
