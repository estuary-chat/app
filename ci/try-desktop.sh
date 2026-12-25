#!/usr/bin/env bash
# Starts Estuary as a user would and checks that it works, on Linux or macOS (Windows:
# ci/try-desktop.ps1). .github/workflows/release.yml runs it for each desktop package before it may
# go into a release (ci/try-linux.sh for Linux's):
#
#   ci/try-desktop.sh <data folder> <output folder> <command> [arguments…]
#
# The data folder is the one the app will use (Linux: $XDG_DATA_HOME/estuary; macOS:
# ~/Library/Application Support/Estuary). Its MCP server is turned on there first (on port 47899,
# for the try), and then:
# - the server must answer within 3 minutes: initialize, the tools, and list_accounts, which goes
#   through the Rust core (so the app and its core both started);
# - the app must still be running a minute after it started (the window came up and stayed);
# - where there's xwininfo, its window must have the name the menu entry gives for it.
# The app's output and the core's log are left in the output folder. Exits 1 if anything fails.
set -uo pipefail

data="${1:?usage: ci/try-desktop.sh <data folder> <output folder> <command> [arguments…]}"
out="${2:?}"
shift 2
[ $# -gt 0 ] || { echo "No command to start" >&2; exit 2; }
port=47899
url="http://127.0.0.1:$port/mcp"

mkdir -p "$data" "$out"
printf 'enabled=true\nport=%s\n' "$port" > "$data/mcp.properties"

# In a session of its own where there's setsid (Linux), so everything it starts stops with it.
if command -v setsid > /dev/null; then
  setsid "$@" > "$out/output.txt" 2>&1 &
  group=1
else
  "$@" > "$out/output.txt" 2>&1 &
  group=
fi
pid=$!
start=$SECONDS

stop() {
  if [ -n "$group" ]; then kill -- "-$pid" 2> /dev/null; else kill "$pid" 2> /dev/null; fi
  wait "$pid" 2> /dev/null
}
logs() { cp -R "$data/core/logs" "$out/core-logs" 2> /dev/null || true; }
fail() {
  echo "::error::$*"
  stop
  logs
  # Why, in the job's log: the end of what the app printed.
  if [ -s "$out/output.txt" ]; then
    echo "::group::The end of Estuary's output (output.txt)"
    tail -n 40 "$out/output.txt"
    echo "::endgroup::"
  fi
  exit 1
}

up=
while [ $((SECONDS - start)) -lt 180 ]; do
  kill -0 "$pid" 2> /dev/null || { wait "$pid"; fail "Estuary exited after $((SECONDS - start)) s (status $?)"; }
  # Any HTTP answer will do (405 without a POST): the server is up.
  if curl -s -o /dev/null -m 2 "$url"; then up=1; break; fi
  sleep 1
done
[ -n "$up" ] || fail "Estuary's MCP server didn't answer within 3 minutes"
echo "MCP server up after $((SECONDS - start)) s"

token="$(cat "$data/mcp-token" 2> /dev/null)" || fail "No MCP token in $data"
call() {
  curl -s -m 60 -H "Authorization: Bearer $token" -H 'Content-Type: application/json' -d "$2" "$url" > "$out/$1.json"
}
call initialize '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"release-try","version":"1"}}}'
grep -q '"serverInfo"' "$out/initialize.json" || fail "MCP initialize didn't answer as expected (initialize.json)"
call tools '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
grep -q '"list_accounts"' "$out/tools.json" || fail "MCP tools/list lacks list_accounts (tools.json)"
call accounts '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"list_accounts","arguments":{}}}'
grep -q '"isError":false' "$out/accounts.json" || fail "list_accounts (the Rust core) failed (accounts.json)"
echo "MCP answered: the app and its core work"

while [ $((SECONDS - start)) -lt 60 ]; do sleep 1; done
kill -0 "$pid" 2> /dev/null || { wait "$pid"; fail "Estuary exited within a minute (status $?)"; }
echo "Estuary is running after $((SECONDS - start)) s"
# Docks on Linux find the icon by the windows' name, which the menu entry gives (LinuxMenuTask).
if command -v xwininfo > /dev/null; then
  xwininfo -root -tree > "$out/windows.txt" 2>&1
  grep -q '"Estuary": ("chat-estuary-desktop-MainKt"' "$out/windows.txt" || fail "The window isn't named as the menu entry says (windows.txt)"
fi
stop
logs
