#!/bin/zsh
set -eu
cd "${0:A:h}"

# Finder can launch Terminal without the PATH used by a development shell.
export PATH="$PATH:$HOME/.local/share/mise/shims:/opt/homebrew/bin:/usr/local/bin"
if ! command -v node >/dev/null; then
  print -u2 '请先安装 Node.js 22 或更新版本，再双击此文件。'
  exit 1
fi

port=${PORT:-8787}
url="http://127.0.0.1:$port"
portal_is_running() {
  node --input-type=module - "$url/api/health" <<'JS'
try {
  const response = await fetch(process.argv[2], { signal: AbortSignal.timeout(1500) });
  const health = await response.json();
  process.exitCode = health.service === 'pico-photo-portal' ? 0 : 1;
} catch {
  process.exitCode = 1;
}
JS
}
if portal_is_running; then
  open "$url"
  exit 0
fi
print "拾景地址为 $url 。演示期间请让这个终端保持运行。"
(
  for attempt in {1..25}; do
    if portal_is_running; then
      open "$url"
      break
    fi
    sleep 0.2
  done
) &
exec node server/index.mjs
