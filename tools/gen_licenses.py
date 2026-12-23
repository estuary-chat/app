"""Writes the open-source libraries in an app and their licence texts, for the Open-source licences
screen. Run it before a release (from the repository root, with cargo on PATH):

    python tools/gen_licenses.py            # android/src/main/assets/licenses.json
    python tools/gen_licenses.py desktop    # desktop/src/main/resources/licenses.json

Rust: every crate linked into that app's build of estuary-core, and on the desktop of the web view
helper it carries too (estuary-webview: normal dependencies, for its targets), with the
licence/notice files it ships (identical texts stored once).
JVM: the libraries the app declares and the ones they bring along (LiveKit's on Android, the
Java runtime the desktop installers carry), each with its licence text.
"""
import sys
import hashlib
import json
import os
import re
import subprocess

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# Per app: where the list goes, the targets its Rust is built for, and the crates it carries.
APPS = {
    'android': (os.path.join(ROOT, 'android', 'src', 'main', 'assets', 'licenses.json'),
                ['aarch64-linux-android'],
                ['estuary-core']),
    'desktop': (os.path.join(ROOT, 'desktop', 'src', 'main', 'resources', 'licenses.json'),
                ['x86_64-pc-windows-msvc', 'aarch64-pc-windows-msvc',
                 'x86_64-unknown-linux-gnu', 'aarch64-unknown-linux-gnu',
                 'x86_64-apple-darwin', 'aarch64-apple-darwin'],
                # The core, and the extensions' web views (the helper program, or the library on macOS).
                ['estuary-core', 'estuary-webview']),
}
LICENSE_FILE = re.compile(r'^(licen[cs]e|copying|notice|copyright)', re.I)

# (name, licence, url, texts): texts are 'apache', ('mit', copyright holders),
# ('bsd3', copyright holders), ('bsd2', copyright holders) or ('notice', text).
ANDROID = [
    ('AndroidX (Activity, Annotation, Biometric, Browser, CameraX, Compose, Core, Fragment, Lifecycle, Media3, Navigation 3, WebKit), and the emoji lists of its emoji picker (Emoji2), bundled with the app', 'Apache-2.0', 'https://developer.android.com/jetpack/androidx', ['apache']),
    ('Compose Multiplatform (resources: shared strings, icons and fonts)', 'Apache-2.0', 'https://github.com/JetBrains/compose-multiplatform', ['apache']),
    ('gemoji (the :shortcodes: of emoji, bundled as data)', 'MIT', 'https://github.com/github/gemoji', [('mit', '2019 GitHub, Inc.')]),
    ('Kotlin standard library, kotlinx.coroutines, kotlinx.serialization and kotlinx-datetime', 'Apache-2.0', 'https://github.com/Kotlin/kotlinx.coroutines', ['apache']),
    ('Coil (with coil-gif)', 'Apache-2.0', 'https://github.com/coil-kt/coil', ['apache']),
    ('Lottie for Android (lottie, lottie-compose)', 'Apache-2.0', 'https://github.com/airbnb/lottie-android', ['apache']),
    ('Compose Rich Editor (richeditor-compose)', 'Apache-2.0', 'https://github.com/MohamedRejeb/compose-rich-editor', ['apache']),
    ('Ksoup (ksoup-html, ksoup-entities; for Compose Rich Editor)', 'Apache-2.0', 'https://github.com/MohamedRejeb/Ksoup', ['apache']),
    ('JetBrains Markdown (for Compose Rich Editor)', 'Apache-2.0', 'https://github.com/JetBrains/markdown', ['apache']),
    ('ZXing', 'Apache-2.0', 'https://github.com/zxing/zxing', ['apache']),
    ('JNA (Java Native Access)', 'Apache-2.0 OR LGPL-2.1-or-later (used under Apache-2.0)', 'https://github.com/java-native-access/jna', ['apache']),
    ('rustls-platform-verifier (Android part, a modified copy)', 'MIT OR Apache-2.0', 'https://github.com/rustls/rustls-platform-verifier', ['apache']),
    ('Material Color Utilities (materialkolor)', 'Apache-2.0', 'https://github.com/jordond/MaterialKolor', ['apache']),
    # Matrix push: Firebase Cloud Messaging and what it brings along, and UnifiedPush.
    ('Firebase Cloud Messaging (firebase-messaging, firebase-common, firebase-installations, firebase-datatransport, firebase-encoders)', 'Apache-2.0', 'https://github.com/firebase/firebase-android-sdk', ['apache']),
    ('Google Android DataTransport (transport-api, transport-backend-cct, transport-runtime)', 'Apache-2.0', 'https://github.com/firebase/firebase-android-sdk', ['apache']),
    ('Google Play services client libraries (play-services-basement, play-services-base, play-services-tasks, play-services-cloud-messaging, play-services-stats)', 'Android Software Development Kit License', 'https://developers.google.com/android/guides/overview', [('notice', 'The Google Play services client libraries are provided by Google under the Android Software Development Kit License Agreement (https://developer.android.com/studio/terms). They are used only for Firebase push, when Google Play services are on the phone.')]),
    # Maps: MapLibre Native and its parts; the map data is OpenStreetMap's (ODbL), tiles OpenFreeMap's.
    ('MapLibre Android (MapLibre Native)', 'BSD-2-Clause', 'https://github.com/maplibre/maplibre-native', [('bsd2', 'MapLibre contributors; 2014-2020 Mapbox')]),
    ('MapLibre Android gestures', 'BSD-2-Clause', 'https://github.com/maplibre/maplibre-gestures-android', [('bsd2', 'MapLibre contributors; Mapbox')]),
    ('MapLibre Java (GeoJSON and Turf)', 'Apache-2.0', 'https://github.com/maplibre/maplibre-java', ['apache']),
    ('Timber (used by MapLibre)', 'Apache-2.0', 'https://github.com/JakeWharton/timber', ['apache']),
    ('Map data and tiles', 'ODbL / OpenFreeMap', 'https://openfreemap.org', [('notice', 'Maps show data © OpenStreetMap contributors (https://www.openstreetmap.org/copyright), available under the Open Database License, in the OpenMapTiles schema (© OpenMapTiles, https://openmaptiles.org), with tiles and styles from OpenFreeMap (https://openfreemap.org).')]),
    ('UnifiedPush connector', 'Apache-2.0', 'https://codeberg.org/UnifiedPush/android-connector', ['apache']),
    ('Tink for Android (tink-android, for the UnifiedPush connector; includes a shaded copy of Protocol Buffers)', 'Apache-2.0', 'https://github.com/tink-crypto/tink-java', ['apache']),
    ('Gson (used by Tink)', 'Apache-2.0', 'https://github.com/google/gson', ['apache']),
    # Calls (MatrixRTC media) and what the LiveKit SDK brings along.
    ('LiveKit Android SDK (livekit-android, livekit-ffi-android)', 'Apache-2.0', 'https://github.com/livekit/client-sdk-android', ['apache']),
    ('WebRTC (webrtc-sdk build for LiveKit)', 'BSD-3-Clause', 'https://github.com/webrtc-sdk/webrtc', [('bsd3', 'The WebRTC project authors')]),
    ('audioswitch (davidliu fork of twilio/audioswitch)', 'Apache-2.0', 'https://github.com/davidliu/audioswitch', ['apache']),
    ('OkHttp and Okio', 'Apache-2.0', 'https://github.com/square/okhttp', ['apache']),
    ('Dagger', 'Apache-2.0', 'https://github.com/google/dagger', ['apache']),
    ('Protocol Buffers (protobuf-javalite)', 'BSD-3-Clause', 'https://github.com/protocolbuffers/protobuf', [('bsd3', 'Google Inc.')]),
    ('semver4j', 'MIT', 'https://github.com/vdurmont/semver4j', [('mit', 'Vincent DURMONT')]),
    ('JWTDecode.Android', 'MIT', 'https://github.com/auth0/JWTDecode.Android', [('mit', 'Auth0, Inc.')]),
    ('JAIN-SIP RI (android-jain-sip-ri)', 'Public domain', 'https://github.com/usnistgov/jsip', [('notice', 'This software was developed at the National Institute of Standards and Technology (NIST) by employees of the Federal Government in the course of their official duties. Pursuant to title 17 Section 105 of the United States Code this software is not subject to copyright protection and is in the public domain.')]),
]

# LiveKit's WebRTC build in the desktop core (webrtc-sys downloads it; LICENSE.md lists everything
# it bundles, FFmpeg's LGPL among them).
WEBRTC_NOTICE = ("The desktop core links LiveKit's prebuilt WebRTC (webrtc-a6e4448, built from "
                 'https://github.com/webrtc-sdk/webrtc). It includes FFmpeg (https://ffmpeg.org), for H.264 '
                 'video, under the GNU Lesser General Public License version 2.1 or later; the FFmpeg source '
                 'WebRTC builds is at https://chromium.googlesource.com/chromium/third_party/ffmpeg. '
                 "Estuary's own source, to build the core with another FFmpeg, is at "
                 'https://github.com/estuary-chat/app.')

# The desktop app's JVM side: what the installers carry (desktop/build/compose/binaries/main/app/).
DESKTOP = [
    ('Compose Multiplatform (runtime, UI, foundation, Material, Material 3, resources, desktop window) and Skiko', 'Apache-2.0', 'https://github.com/JetBrains/compose-multiplatform', ['apache']),
    ('Skia (graphics, in Skiko)', 'BSD-3-Clause', 'https://skia.org', [('bsd3', 'Google Inc.')]),
    ('gemoji (the :shortcodes: of emoji, bundled as data)', 'MIT', 'https://github.com/github/gemoji', [('mit', '2019 GitHub, Inc.')]),
    ('AndroidX multiplatform libraries (Annotation, Collection, Arch Core, Lifecycle, SavedState, Navigation 3, NavigationEvent, Graphics Shapes, Window, Adaptive), and the emoji lists of AndroidX Emoji2, bundled with the app', 'Apache-2.0', 'https://developer.android.com/jetpack/androidx', ['apache']),
    ('Kotlin standard library, kotlinx.coroutines, kotlinx.serialization, kotlinx-datetime and atomicfu', 'Apache-2.0', 'https://github.com/Kotlin/kotlinx.coroutines', ['apache']),
    ('Coil, and Okio', 'Apache-2.0', 'https://github.com/coil-kt/coil', ['apache']),
    ('Compose Rich Editor (richeditor-compose)', 'Apache-2.0', 'https://github.com/MohamedRejeb/compose-rich-editor', ['apache']),
    ('Ksoup (ksoup-html, ksoup-entities; for Compose Rich Editor)', 'Apache-2.0', 'https://github.com/MohamedRejeb/Ksoup', ['apache']),
    ('JetBrains Markdown (for Compose Rich Editor)', 'Apache-2.0', 'https://github.com/JetBrains/markdown', ['apache']),
    ('JNA (Java Native Access: jna, jna-platform)', 'Apache-2.0 OR LGPL-2.1-or-later (used under Apache-2.0)', 'https://github.com/java-native-access/jna', ['apache']),
    ('Material Color Utilities (materialkolor)', 'Apache-2.0', 'https://github.com/jordond/MaterialKolor', ['apache']),
    ('JetBrains Runtime API (jbr-api), JetBrains Java Annotations, JSpecify, Poko annotations', 'Apache-2.0', 'https://github.com/JetBrains/JetBrainsRuntimeApi', ['apache']),
    ('ComposeMediaPlayer (video; uses the system\'s Media Foundation or GStreamer)', 'MIT', 'https://github.com/kdroidFilter/ComposeMediaPlayer', [('mit', '2025 Elie G.')]),
    ('FileKit (filekit-core, for ComposeMediaPlayer)', 'MIT', 'https://github.com/vinceglb/FileKit', [('mit', '2026 Vincent Guillebaud')]),
    ('kotlinx-io', 'Apache-2.0', 'https://github.com/Kotlin/kotlinx-io', ['apache']),
    ('Compottie (compottie-lite, Lottie stickers)', 'MIT', 'https://github.com/alexzhirkevich/compottie', [('mit', '2023 Alexander Zhirkevich')]),
    ('Keight (keight-core, for Compottie)', 'MIT', 'https://github.com/alexzhirkevich/keight', [('mit', '2025 Alexander Zhirkevich')]),
    ('Nucleus (nucleus.tray, nucleus.notification-*, core-runtime, darkmode-detector, freedesktop-icons: the tray menu and system notifications)', 'MIT', 'https://github.com/NucleusFramework/Nucleus', [('mit', '2026 Elie Gambache')]),
    ('stb_image and stb_image_resize2 (in Nucleus\'s Linux tray library)', 'MIT', 'https://github.com/nothings/stb', [('mit', '2017 Sean Barrett')]),
    ('MapLibre Compose (maps)', 'BSD-3-Clause', 'https://github.com/maplibre/maplibre-compose', [('bsd3', '2024, MapLibre Compose contributors')]),
    ('MapLibre Native FFI (MapLibre Native for the desktop), with the notices of what it bundles', 'BSD-2-Clause and others (texts below)', 'https://github.com/maplibre/maplibre-native-ffi', [('jar', 'org.maplibre.nativeffi')]),
    ('LWJGL 3 (for MapLibre Native FFI)', 'BSD-3-Clause', 'https://www.lwjgl.org', [('bsd3', '2012-present Lightweight Java Game Library')]),
    ('spatial-k (GeoJSON, for MapLibre Compose)', 'MIT', 'https://github.com/maplibre/spatial-k', [('mit', '2025 MapLibre Contributors; 2020 Derek Ellis')]),
    ('dbus-java (Linux, for MapLibre Compose)', 'MIT', 'https://github.com/hypfvieh/dbus-java', [('mit', '2005-2006 Matthew Johnson; 2017-2021 David M.')]),
    ('HTML converter for Compose (htmlconverter, for MapLibre Compose)', 'Apache-2.0', 'https://github.com/cbeyls/HtmlConverterCompose', ['apache']),
    ('Map data and tiles', 'ODbL / OpenFreeMap', 'https://openfreemap.org', [('notice', 'Maps show data © OpenStreetMap contributors (https://www.openstreetmap.org/copyright), available under the Open Database License, in the OpenMapTiles schema (© OpenMapTiles, https://openmaptiles.org), with tiles and styles from OpenFreeMap (https://openfreemap.org).')]),
    ("WebRTC (LiveKit's build, linked into the core for calls), with what it bundles: FFmpeg, OpenH264, libvpx, dav1d, Opus, BoringSSL, Abseil, libc++ and others", 'BSD-3-Clause; FFmpeg LGPL-2.1-or-later; others (texts below)', 'https://github.com/livekit/rust-sdks', [('notice', WEBRTC_NOTICE), ('webrtc',)]),
    ('Java runtime (OpenJDK, carried by the installers)', 'GPL-2.0-only WITH Classpath-exception-2.0', 'https://openjdk.org', [('notice', 'The installers carry a Java runtime built from OpenJDK, which is licensed under the GNU General Public License, version 2, with the Classpath Exception (https://openjdk.org/legal/gplv2+ce.html). Its licence and third-party notices are in the "runtime/legal" folder of the installed app.')]),
]


MIT = """MIT License

Copyright (c) {authors}

Permission is hereby granted, free of charge, to any person obtaining a copy of this software and
associated documentation files (the "Software"), to deal in the Software without restriction,
including without limitation the rights to use, copy, modify, merge, publish, distribute,
sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or
substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT
NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT
OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE."""


BSD3 = """BSD 3-Clause License

Copyright (c) {authors}. All rights reserved.

Redistribution and use in source and binary forms, with or without modification, are permitted
provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this list of conditions
   and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright notice, this list of
   conditions and the following disclaimer in the documentation and/or other materials provided
   with the distribution.
3. Neither the name of the copyright holder nor the names of its contributors may be used to
   endorse or promote products derived from this software without specific prior written
   permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER
IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF
THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE."""


BSD2 = """BSD 2-Clause License

Copyright (c) {authors}. All rights reserved.

Redistribution and use in source and binary forms, with or without modification, are permitted
provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this list of conditions
   and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright notice, this list of
   conditions and the following disclaimer in the documentation and/or other materials provided
   with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER
IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF
THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE."""


def cargo_metadata(targets):
    platforms = [arg for target in targets for arg in ('--filter-platform', target)]
    out = subprocess.run(
        ['cargo', 'metadata', '--format-version', '1', *platforms,
         '--manifest-path', os.path.join(ROOT, 'rust', 'core', 'Cargo.toml')],
        # In the workspace, so rustup uses the toolchain rust/rust-toolchain.toml pins.
        cwd=os.path.join(ROOT, 'rust'),
        check=True, capture_output=True, text=True, encoding='utf-8',
    ).stdout
    return json.loads(out)


def jar_notices(group):
    """The licence and notice texts inside the newest jar of a Maven [group] in Gradle's cache
    (META-INF/LICENSE and META-INF/licenses/**): what a library says it bundles, verbatim."""
    import glob
    import zipfile
    root = os.path.join(os.path.expanduser('~'), '.gradle', 'caches', 'modules-2', 'files-2.1', group)
    jars = sorted(glob.glob(os.path.join(root, '**', '*natives*.jar'), recursive=True) or
                  glob.glob(os.path.join(root, '**', '*.jar'), recursive=True), key=os.path.getmtime)
    if not jars:
        sys.exit(f'no jar of {group} in the Gradle cache: build the desktop app first')
    texts = []
    with zipfile.ZipFile(jars[-1]) as jar:
        for name in sorted(jar.namelist()):
            if name == 'META-INF/LICENSE' or (name.startswith('META-INF/licenses/') and not name.endswith('/')):
                texts.append(jar.read(name).decode('utf-8', errors='replace'))
    return texts


def webrtc_notices():
    """LICENSE.md of the newest WebRTC build cargo downloaded (rust/target/**/livekit_webrtc)."""
    import glob
    found = sorted(glob.glob(os.path.join(ROOT, 'rust', 'target', '**', 'livekit_webrtc', '**', 'LICENSE.md'),
                             recursive=True), key=os.path.getmtime)
    if not found:
        sys.exit('no LiveKit WebRTC build under rust/target: build the desktop core first')
    with open(found[-1], encoding='utf-8', errors='replace') as f:
        return f.read()


def shipped_packages(meta, roots):
    """Packages reachable from the crates [roots] through normal (not dev or build) dependencies,
    other than our own (the workspace's crates)."""
    nodes = {n['id']: n for n in meta['resolve']['nodes']}
    seen, todo = set(), [p['id'] for p in meta['packages'] if p['name'] in roots and p['id'] in meta['workspace_members']]
    if len(todo) != len(roots):
        sys.exit(f'not all of {roots} are in the workspace')
    while todo:
        current = todo.pop()
        if current in seen:
            continue
        seen.add(current)
        for dep in nodes[current]['deps']:
            if any(k['kind'] is None for k in dep['dep_kinds']):
                todo.append(dep['pkg'])
    ours = set(meta['workspace_members'])
    return [p for p in meta['packages'] if p['id'] in seen and p['id'] not in ours]


def main():
    app = sys.argv[1] if len(sys.argv) > 1 else 'android'
    if app not in APPS:
        sys.exit(f"usage: gen_licenses.py [{'|'.join(APPS)}]")
    out_path, targets, roots = APPS[app]
    jvm = ANDROID if app == 'android' else DESKTOP
    meta = cargo_metadata(targets)
    texts, libraries = {}, []

    def keep(text):
        text = text.replace('\r\n', '\n').strip()
        key = hashlib.sha1(text.encode('utf-8')).hexdigest()[:12]
        texts.setdefault(key, text)
        return key

    apache = None
    for package in sorted(shipped_packages(meta, roots), key=lambda p: p['name']):
        folder = os.path.dirname(package['manifest_path'])
        refs = []
        for name in sorted(os.listdir(folder)):
            path = os.path.join(folder, name)
            if os.path.isfile(path) and LICENSE_FILE.match(name):
                with open(path, encoding='utf-8', errors='replace') as f:
                    text = f.read()
                refs.append(keep(text))
                if apache is None and 'Apache License' in text and 'Version 2.0' in text and len(text) > 9000:
                    apache = refs[-1]
        libraries.append({
            'name': package['name'],
            'version': package['version'],
            'license': package.get('license') or 'see text',
            'url': package.get('repository') or package.get('homepage') or '',
            'texts': refs,
            'kind': 'rust',
        })
    # Crates that don't ship their licence file: the standard text of the licence they name.
    mpl = next((k for k, t in texts.items() if 'Mozilla Public License Version 2.0' in t and len(t) > 9000), None)
    for library, package in zip(libraries, sorted(shipped_packages(meta, roots), key=lambda p: p["name"])):
        if library['texts']:
            continue
        spdx = library['license']
        if 'MIT' in spdx:
            authors = ', '.join(package.get('authors') or []) or f"the {package['name']} authors"
            library['texts'].append(keep(MIT.format(authors=authors)))
        if 'Apache-2.0' in spdx and apache:
            library['texts'].append(apache)
        if 'MPL-2.0' in spdx and mpl:
            library['texts'].append(mpl)
    for name, licence, url, kinds in jvm:
        shown = []
        for kind in kinds:
            if kind == 'apache':
                if apache:
                    shown.append(apache)
            elif kind[0] == 'mit':
                shown.append(keep(MIT.format(authors=kind[1])))
            elif kind[0] == 'bsd3':
                shown.append(keep(BSD3.format(authors=kind[1])))
            elif kind[0] == 'bsd2':
                shown.append(keep(BSD2.format(authors=kind[1])))
            elif kind[0] == 'notice':
                shown.append(keep(kind[1]))
            elif kind[0] == 'webrtc':
                shown.append(keep(webrtc_notices()))
            elif kind[0] == 'jar':
                shown.extend(keep(text) for text in jar_notices(kind[1]))
        libraries.append({'name': name, 'version': '', 'license': licence, 'url': url,
                          'texts': shown, 'kind': 'android' if app == 'android' else 'jvm'})
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with open(out_path, 'w', encoding='utf-8', newline='\n') as f:
        json.dump({'libraries': libraries, 'texts': texts}, f, ensure_ascii=False, separators=(',', ':'))
    missing = [f"{l['name']} ({l['license']})" for l in libraries if not l['texts']]
    print(f"{len(libraries)} libraries, {len(texts)} distinct texts, {os.path.getsize(out_path) // 1024} KiB -> {out_path}")
    if missing:
        print('no licence file shipped (licence named in Cargo.toml only):', ', '.join(missing))


if __name__ == '__main__':
    main()
