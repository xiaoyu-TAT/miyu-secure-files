#!/usr/bin/env python3
"""交互导入专用密钥。只写用户配置目录中的新文件，无网络操作。"""

from getpass import GetPassWarning, getpass
import os
from pathlib import Path
import re
import sys
import warnings


# 仅在本机交互终端接收输入。项目内路径、已有目标或无法关闭回显时停止，不覆盖现有配置。
def main():
    if not sys.stdin.isatty():
        raise SystemExit('请在本机终端直接运行，输入密钥时不会回显。')

    project = Path(__file__).resolve().parents[3]
    directory = Path.home() / '.config' / 'miyu'
    # 先解析目录，再创建文件，避免配置目录的符号链接把密钥导向项目。
    if directory.resolve().is_relative_to(project):
        raise SystemExit('密钥目录必须位于项目之外。')

    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    target = directory.resolve(strict=True) / 'DEEPSEEK_API_KEY'
    if target.parent.is_relative_to(project):
        raise SystemExit('密钥目录必须位于项目之外。')
    if target.exists() or target.is_symlink():
        raise SystemExit('专用密钥文件已经存在。需要更换时，请先在本机移走原文件。')

    with warnings.catch_warnings():
        warnings.simplefilter('error', GetPassWarning)
        try:
            secret = getpass('粘贴 DeepSeek API Key 后按回车（不回显）：').strip()
        except GetPassWarning:
            raise SystemExit('无法关闭输入回显，未保存密钥。') from None
    if not re.fullmatch(r'[A-Za-z0-9_-]{16,200}', secret):
        raise SystemExit('密钥格式无效，未保存。')

    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
    try:
        with os.fdopen(os.open(target, flags, 0o600), 'w', encoding='utf-8') as credentials:
            os.fchmod(credentials.fileno(), 0o600)
            credentials.write(secret + '\n')
    except FileExistsError:
        raise SystemExit('专用密钥文件已经存在，未覆盖。') from None
    print(f'已保存至项目外的私有文件 {target}')


if __name__ == '__main__':
    main()
