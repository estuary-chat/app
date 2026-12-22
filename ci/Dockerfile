# The image releases are built in (.github/workflows/release.yml runs ci/release-build.sh in it), so
# a release downloads almost nothing: the JDK, the Android SDK (platform, build tools, NDK), Rust
# with the Android targets, cargo-ndk and Gradle, plus the crates and Gradle libraries the
# repository needed when the image was built (newer ones are still fetched by the build).
#
# Build and push it with the "Build CI image" workflow (or ci/build-image.sh from the repository
# root) whenever a version below, rust/rust-toolchain.toml, the Gradle wrapper or many dependencies
# change. The release build checks that the image matches the repository and says when it doesn't.
#
# It can be built on an ARM machine for the x86_64 runner: Docker then emulates x86_64, which is
# fine for downloading and unpacking but not for running rustc (it crashes under QEMU). So
# everything that runs rustc or cargo happens in the first stage, natively on the building
# machine, for the image's platform.
#
# The build context is the repository (see .dockerignore: no keys, keystore.properties,
# local.properties, .git or build outputs go in), used only to pre-fetch dependencies.

ARG CARGO_NDK_VERSION=4.1.2

# --- What the pre-fetching needs -----------------------------------------------------------------
# Only the Cargo manifests (crate sources become empty placeholders) and Gradle's build files.
# This stage runs again whenever anything in the repository changes, but it's quick; the slow
# steps below copy its output, and Docker caches them by content, so they run again only when a
# manifest or build file did change.
FROM --platform=$BUILDPLATFORM alpine:3.25 AS inputs
COPY . /src
RUN cd /src && mkdir -p /cargo /gradle \
    && { echo rust/Cargo.lock; find . -path ./rust/target -prune -o -name Cargo.toml -print; } \
        | tar -cf - -T - | tar -xf - -C /cargo \
    && find /cargo -name Cargo.toml | while read -r manifest; do \
        crate="${manifest#/cargo/}"; crate="${crate%Cargo.toml}"; \
        for target in lib.rs main.rs; do \
            if [ -f "/src/${crate}src/$target" ]; then mkdir -p "/cargo/${crate}src"; : > "/cargo/${crate}src/$target"; fi; \
        done; \
    done \
    && { for f in settings.gradle.kts build.gradle.kts gradle.properties rust/Cargo.lock android/build.gradle.kts shared/build.gradle.kts bindings/build.gradle.kts ci/prefetch.init.gradle.kts; do \
            [ -f "$f" ] && echo "$f"; \
        done; find gradle buildSrc -type f; } \
        | tar -cf - -T - | tar -xf - -C /gradle

# --- Rust tools, built natively ------------------------------------------------------------------
# cargo-ndk, compiled for the image's platform (cross-compiled when it differs), and the crates
# (`cargo fetch`: sources, not tied to a platform).
FROM --platform=$BUILDPLATFORM ubuntu:24.04 AS rust
ARG TARGETARCH
ARG BUILDARCH
ARG CARGO_NDK_VERSION
RUN apt-get update -qq \
    && apt-get install -y -qq --no-install-recommends ca-certificates curl gcc libc6-dev \
    && if [ "$TARGETARCH" != "$BUILDARCH" ]; then \
        case "$TARGETARCH" in \
            amd64) apt-get install -y -qq --no-install-recommends gcc-x86-64-linux-gnu libc6-dev-amd64-cross ;; \
            arm64) apt-get install -y -qq --no-install-recommends gcc-aarch64-linux-gnu libc6-dev-arm64-cross ;; \
        esac; \
    fi \
    && rm -rf /var/lib/apt/lists/*
COPY rust/rust-toolchain.toml /tmp/toolchain/rust-toolchain.toml
RUN case "$TARGETARCH" in \
        amd64) target=x86_64-unknown-linux-gnu ;; \
        arm64) target=aarch64-unknown-linux-gnu ;; \
        *) echo "unsupported platform $TARGETARCH" >&2; exit 1 ;; \
    esac \
    && curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs \
        | sh -s -- -y --profile minimal --default-toolchain none \
    && . /root/.cargo/env \
    && channel="$(sed -n 's/^channel = "\(.*\)"/\1/p' /tmp/toolchain/rust-toolchain.toml)" \
    && rustup toolchain install "$channel" --profile minimal --target "$target" \
    && if [ "$TARGETARCH" != "$BUILDARCH" ]; then \
        export "CARGO_TARGET_$(echo "$target" | tr 'a-z-' 'A-Z_')_LINKER=$(echo "$target" | sed 's/-unknown//')-gcc"; \
    fi \
    && RUSTUP_TOOLCHAIN="$channel" cargo install cargo-ndk --version "$CARGO_NDK_VERSION" \
        --locked --target "$target" --root /out \
    && echo "$channel" > /out/rust-channel
COPY --from=inputs /cargo /tmp/estuary
# RUSTUP_TOOLCHAIN: the pinned toolchain without the components and Android targets
# rust-toolchain.toml would add here (the image gets those below).
RUN . /root/.cargo/env \
    && cd /tmp/estuary/rust \
    && RUSTUP_TOOLCHAIN="$(cat /out/rust-channel)" cargo fetch --locked

# --- The image -------------------------------------------------------------------------------------
FROM eclipse-temurin:25-jdk-noble

# Links the package on ghcr.io to the repository (and its access).
LABEL org.opencontainers.image.source=https://github.com/estuary-chat/app

# Keep these in step with gradle/libs.versions.toml (ndk) and readme.md › "Prerequisites".
ARG ANDROID_NDK_VERSION=27.3.13750724
# Platforms have minor versions now: the package is "platforms;android-37.1" (compileSdk 37.1:
# Jetpack Compose 1.13 needs it).
ARG ANDROID_PLATFORM=android-37.1
ARG ANDROID_BUILD_TOOLS=37.0.0
ARG CMDLINE_TOOLS_BUILD=17093898

ENV ANDROID_HOME=/opt/android-sdk
ENV PATH=/root/.cargo/bin:/opt/gradle/bin:${ANDROID_HOME}/cmdline-tools/latest/bin:${PATH}

# Tools for the Rust build scripts (aws-lc-sys needs cmake and perl) and the SDK.
RUN apt-get update -qq \
    && apt-get install -y -qq --no-install-recommends \
        ca-certificates curl unzip git build-essential cmake perl pkg-config python3 \
    && rm -rf /var/lib/apt/lists/*

# Android SDK: command-line tools, then the platform, build tools and the NDK.
RUN mkdir -p "$ANDROID_HOME/cmdline-tools" \
    && curl -fL --retry 5 --retry-all-errors --connect-timeout 60 -o /tmp/cmdline-tools.zip \
        "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS_BUILD}_latest.zip" \
    && unzip -q /tmp/cmdline-tools.zip -d "$ANDROID_HOME/cmdline-tools" \
    && mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest" \
    && rm /tmp/cmdline-tools.zip \
    && (yes | sdkmanager --licenses > /dev/null) \
    && sdkmanager --install "platform-tools" "platforms;${ANDROID_PLATFORM}" \
        "build-tools;${ANDROID_BUILD_TOOLS}" "ndk;${ANDROID_NDK_VERSION}" > /dev/null

# Rust: rustup and the toolchain rust-toolchain.toml pins, with its components and Android
# targets (only downloaded and unpacked: nothing runs rustc here). Then cargo-ndk and the crates
# from the first stage.
COPY rust/rust-toolchain.toml /tmp/toolchain/rust-toolchain.toml
RUN curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs \
        | sh -s -- -y --profile minimal --default-toolchain none \
    && cd /tmp/toolchain && rustup toolchain install
COPY --from=rust /out/bin/cargo-ndk /root/.cargo/bin/cargo-ndk
COPY --from=rust /root/.cargo/registry /root/.cargo/registry

# Gradle: the version and checksum the wrapper names (the build runs `gradle`, not ./gradlew).
COPY gradle/wrapper/gradle-wrapper.properties /tmp/gradle-wrapper.properties
RUN url="$(sed -n 's/^distributionUrl=//p' /tmp/gradle-wrapper.properties | tr -d '\\')" \
    && sha="$(sed -n 's/^distributionSha256Sum=//p' /tmp/gradle-wrapper.properties)" \
    && curl -fL --retry 5 --retry-all-errors --connect-timeout 60 -o /tmp/gradle.zip "$url" \
    && echo "$sha  /tmp/gradle.zip" | sha256sum -c - \
    && unzip -q /tmp/gradle.zip -d /opt \
    && mv /opt/gradle-* /opt/gradle \
    && rm /tmp/gradle.zip

# What's inside, for the release pipeline to compare with the repository (read from the files
# that pinned them: running rustc or Gradle may not work under emulation).
RUN { \
        echo "IMAGE_NDK=${ANDROID_NDK_VERSION}"; \
        echo "IMAGE_BUILD_TOOLS=${ANDROID_BUILD_TOOLS}"; \
        echo "IMAGE_RUST=$(sed -n 's/^channel = "\(.*\)"/\1/p' /tmp/toolchain/rust-toolchain.toml)"; \
        echo "IMAGE_GRADLE=$(sed -n 's#^distributionUrl=.*/gradle-\(.*\)-bin\.zip#\1#p' /tmp/gradle-wrapper.properties)"; \
    } > /etc/estuary-image \
    && cat /etc/estuary-image \
    && rm -rf /tmp/toolchain /tmp/gradle-wrapper.properties

# The Gradle libraries the build files ask for, kept in ~/.gradle; the files themselves are
# removed. Best effort: the toolchains above are what matters most.
COPY --from=inputs /gradle /tmp/estuary
RUN cd /tmp/estuary \
    && (gradle --no-daemon --no-configuration-cache --console=plain \
            -I ci/prefetch.init.gradle.kts prefetchDependencies \
        || echo "Gradle pre-fetch incomplete; the build fetches the rest") \
    && rm -rf /tmp/estuary /root/.gradle/daemon /root/.gradle/.tmp

WORKDIR /work
