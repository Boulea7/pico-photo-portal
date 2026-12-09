#!/bin/zsh
set -eu
export PATH="${PATH}:/opt/homebrew/bin:/usr/local/bin:${HOME}/.local/share/mise/shims"
if ! command -v node >/dev/null || ! node -e 'process.exit(Number(process.versions.node.split(".")[0]) >= 22 ? 0 : 1)'; then
  print -u2 '投送需要 Node.js 22 或更新版本。安装后请重新打开此命令。'
  exit 1
fi
exec node "${0:A:h}/send-selected-photo.mjs" "$@"
