#!/usr/bin/env bash
# Tries the Linux packages the way people get them, before they may go into a release.
# .github/workflows/release.yml runs it on the Linux runners after building, from the repository's
# root:
#
#   ci/try-linux.sh <packages folder> <checked folder> <output folder>
#
# The packages folder is Compose's binaries folder (deb/, rpm/, appimage/ in it). Each package is
# installed and started (ci/try-desktop.sh checks it), on a virtual display:
# - the DEB with apt in a bare Ubuntu container, then removed again: it has none of a desktop's
#   menu folders, which jpackage's scripts once needed (DebPackage, buildSrc);
# - the RPM with dnf in a Fedora container, then removed (its scripts still need those folders,
#   so the container gets them first);
# - the AppImage on the runner itself.
# A package that passes is copied to <checked folder>/<kind>/ (what the workflow uploads); one that
# fails isn't, and stays out of the release. Exits 1 if any failed; the output folder has each
# one's logs, and the end of the one that says why is printed.
set -uo pipefail

packages="$(cd "${1:?usage: ci/try-linux.sh <packages folder> <checked folder> <output folder>}" && pwd)"
checked="${2:?}"
mkdir -p "$checked" "${3:?}"
out="$(cd "$3" && pwd)"
ci="$(cd "$(dirname "$0")" && pwd)"
# The icon the packages were given: jpackage has installed Java's own instead (LinuxMenuTask).
icons="$(cd "$packages/../../../icons" && pwd)"
failed=0

pass() {
  mkdir -p "$checked/$1"
  cp "$2" "$checked/$1/"
  echo "The $1 passed its try"
}
fail() {
  echo "::error::The $1 failed its try and stays out of the release (logs in the try artifact, $1/)"
  failed=1
}
only() { find "$packages/$1" -maxdepth 1 -name "$2" 2> /dev/null | head -n 1; }

deb="$(only deb '*.deb')"
if [ -n "$deb" ]; then
  mkdir -p "$out/deb"
  if docker run --rm -v "$packages/deb:/packages:ro" -v "$ci:/ci:ro" -v "$icons:/icons:ro" -v "$out/deb:/out" ubuntu:24.04 bash -c '
      export DEBIAN_FRONTEND=noninteractive
      apt-get update -qq > /out/apt-update.log 2>&1
      apt-get install --yes /packages/*.deb xvfb x11-utils curl > /out/apt-install.log 2>&1 \
        || { echo "::error::apt could not install the DEB (apt-install.log)"; tail -n 30 /out/apt-install.log; exit 1; }
      [ "$(sha256sum < /icons/estuary.png)" = "$(sha256sum < /opt/estuary/lib/Estuary.png)" ] \
        || { echo "::error::The menu entry does not have the icon of Estuary"; exit 1; }
      Xvfb :99 -screen 0 1280x800x24 > /out/xvfb.log 2>&1 &
      DISPLAY=:99 bash /ci/try-desktop.sh /root/.local/share/estuary /out /opt/estuary/bin/Estuary || exit 1
      apt-get remove --yes estuary > /out/apt-remove.log 2>&1 \
        || { echo "::error::apt could not remove the DEB (apt-remove.log)"; tail -n 30 /out/apt-remove.log; exit 1; }
    '; then pass deb "$deb"; else fail deb; fi
fi

rpm="$(only rpm '*.rpm')"
if [ -n "$rpm" ]; then
  mkdir -p "$out/rpm"
  if docker run --rm -v "$packages/rpm:/packages:ro" -v "$ci:/ci:ro" -v "$icons:/icons:ro" -v "$out/rpm:/out" fedora:44 bash -c '
      mkdir -p /etc/xdg/menus /usr/share/desktop-directories
      dnf install --assumeyes /packages/*.rpm xorg-x11-server-Xvfb curl procps-ng > /out/dnf-install.log 2>&1 \
        || { echo "::error::dnf could not install the RPM (dnf-install.log)"; tail -n 30 /out/dnf-install.log; exit 1; }
      [ "$(sha256sum < /icons/estuary.png)" = "$(sha256sum < /opt/estuary/lib/Estuary.png)" ] \
        || { echo "::error::The menu entry does not have the icon of Estuary"; exit 1; }
      Xvfb :99 -screen 0 1280x800x24 > /out/xvfb.log 2>&1 &
      DISPLAY=:99 bash /ci/try-desktop.sh /root/.local/share/estuary /out /opt/estuary/bin/Estuary || exit 1
      dnf remove --assumeyes estuary > /out/dnf-remove.log 2>&1 \
        || { echo "::error::dnf could not remove the RPM (dnf-remove.log)"; tail -n 30 /out/dnf-remove.log; exit 1; }
    '; then pass rpm "$rpm"; else fail rpm; fi
fi

appimage="$(only appimage '*.AppImage')"
if [ -n "$appimage" ]; then
  mkdir -p "$out/appimage"
  home="$(mktemp -d)"
  chmod +x "$appimage"
  Xvfb :98 -screen 0 1280x800x24 > "$out/appimage/xvfb.log" 2>&1 &
  xvfb=$!
  # Unpacked to a temporary folder and run from there: no FUSE needed on the runner.
  if HOME="$home" XDG_DATA_HOME="$home/.local/share" XDG_CONFIG_HOME="$home/.config" XDG_CACHE_HOME="$home/.cache" \
    DISPLAY=:98 bash "$ci/try-desktop.sh" "$home/.local/share/estuary" "$out/appimage" "$appimage" --appimage-extract-and-run; then
    pass appimage "$appimage"
  else
    fail appimage
  fi
  kill "$xvfb" 2> /dev/null
  rm -rf "$home"
fi

exit "$failed"
