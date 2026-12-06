#!/usr/bin/env pwsh
# =============================================================================
# Git 代理绕过助手（仅作用于当前终端会话，不修改全局配置）
#
# 背景：本机全局配置了 http.proxy = http://127.0.0.1:7897，
#       但该代理进程未运行，导致 git 访问 GitHub 报：
#         Failed to connect to github.com port 443 via 127.0.0.1
#       而 PowerShell / Maven 直连 GitHub 实际是通的（已实测 Status=200）。
#
# 解决：设置 GIT_CONFIG_GLOBAL=NUL 让 git 忽略全局配置，走直连。
#       （注：git config --local http.proxy "" 无法覆盖全局值，空值会回退到全局）
#
# 用法：
#   . .\scripts\git-direct.ps1          # 在当前会话启用直连
#   git ls-remote upstream HEAD         # 之后所有 git 命令走直连
# =============================================================================

$env:GIT_CONFIG_GLOBAL = "NUL"

Write-Host "[git-direct] 已启用 GitHub 直连（忽略全局代理配置）" -ForegroundColor Green
Write-Host "[git-direct] 验证：git ls-remote upstream HEAD" -ForegroundColor DarkGray

# 可选：如果你希望代理重新可用，把下面两行取消注释即可
# $env:GIT_CONFIG_GLOBAL = "$env:USERPROFILE\.gitconfig"
# Write-Host "[git-direct] 已恢复使用全局代理配置" -ForegroundColor Yellow
