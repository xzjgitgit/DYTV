#!/bin/sh
# Rebrand an upstream source tree to the DYTV identity.
# Usage: sh tools/rebrand.sh [source-root]
# Idempotent: safe to run on an already rebranded tree, and on a freshly merged upstream tree.
# Optional overrides: REBRAND_PKG, REBRAND_APP_NAME, REBRAND_VERSION_CODE, REBRAND_VERSION_NAME
set -e
TARGET="${1:-$PWD}"
TARGET="$(cd "$TARGET" && pwd)"
REBRAND_PKG="${REBRAND_PKG:-com.xzjgitgit.dytv}"
REBRAND_APP_NAME="${REBRAND_APP_NAME:-DYTV}"
REBRAND_VERSION_CODE="${REBRAND_VERSION_CODE:-1}"
REBRAND_VERSION_NAME="${REBRAND_VERSION_NAME:-1.0.0}"
export REBRAND_PKG REBRAND_APP_NAME REBRAND_VERSION_CODE REBRAND_VERSION_NAME
if command -v python >/dev/null 2>&1; then PY=python; else PY=python3; fi
"$PY" - "$TARGET" <<'PY'
import os, re, shutil, sys

root = sys.argv[1]
OLD_PKGS = ('ink.pengfei.douyin', 'com.xzjgitgit.douyintv', 'com.xzjgitgit.dytv')
NEW_PKG = os.environ['REBRAND_PKG']
NEW_SHORT = NEW_PKG.split('.')[-1].lower()
NEW_PREFIX = NEW_SHORT.upper() + '_'
APP = os.environ['REBRAND_APP_NAME']
VC = os.environ['REBRAND_VERSION_CODE']
VN = os.environ['REBRAND_VERSION_NAME']
TEXT_EXT = ('.java', '.xml', '.md', '.sh', '.bat', '.json', '.txt', '.properties')
BUILD_VARS = ('VERSION_CODE', 'VERSION_NAME', 'KEYSTORE', 'SIGN_PROPS', 'STORE_PASS', 'KEY_PASS')

def read(p):
    with open(p, 'r', encoding='utf-8') as f:
        return f.read()

def write(p, s):
    with open(p, 'w', encoding='utf-8', newline='\n') as f:
        f.write(s)

def walk_text(base):
    if not os.path.isdir(base):
        return
    for r, dirs, fs in os.walk(base):
        dirs[:] = [d for d in dirs if d not in ('build', 'backup', '.git', 'libs')]
        for f in fs:
            if f.endswith(TEXT_EXT) and os.path.join(r, f) != os.path.join(root, 'tools', 'rebrand.sh'):
                yield os.path.join(r, f)

# 1. Move Java package directory from any known old package (merge if destination exists).
new_dir = os.path.join(root, 'src', *NEW_PKG.split('.'))
for OLD_PKG in OLD_PKGS:
    old_dir = os.path.join(root, 'src', *OLD_PKG.split('.'))
    if os.path.isdir(old_dir) and old_dir != new_dir:
        os.makedirs(os.path.dirname(new_dir), exist_ok=True)
        if os.path.isdir(new_dir):
            for r, dirs, fs in os.walk(old_dir):
                dest = os.path.join(new_dir, os.path.relpath(r, old_dir))
                os.makedirs(dest, exist_ok=True)
                for f in fs:
                    shutil.move(os.path.join(r, f), os.path.join(dest, f))
            for r, dirs, fs in os.walk(old_dir, topdown=False):
                if not os.listdir(r):
                    os.rmdir(r)
        else:
            shutil.move(old_dir, new_dir)
        p = os.path.dirname(old_dir)
        src_root = os.path.join(root, 'src')
        while p != src_root and os.path.isdir(p) and not os.listdir(p):
            os.rmdir(p)
            p = os.path.dirname(p)

# 2. Package name across source, manifest, scripts and docs.
targets = [os.path.join(root, 'AndroidManifest.xml'), os.path.join(root, 'README.md'),
           os.path.join(root, 'build.sh')]
for base in ('src', 'res', 'tools', 'docs', 'update'):
    targets.extend(walk_text(os.path.join(root, base)))
changed = []
for p in dict.fromkeys(targets):
    if not os.path.isfile(p):
        continue
    s = read(p)
    o = s
    for OLD_PKG in OLD_PKGS:
        s = s.replace(OLD_PKG, NEW_PKG)
    s = s.replace('抖音TV', APP).replace('DouyinTV', APP)
    for v in BUILD_VARS:
        s = s.replace('DOUYIN_' + v, NEW_PREFIX + v)
    rel = os.path.relpath(p, root).replace('\\', '/')
    if rel == 'res/values/strings.xml':
        s = re.sub(r'(<string name="app_name">)[^<]*(</string>)', lambda m: m.group(1) + APP + m.group(2), s)
    elif rel == 'AndroidManifest.xml':
        s = re.sub(r'android:versionCode="\d+"', 'android:versionCode="%s"' % VC, s, count=1)
        s = re.sub(r'android:versionName="[^"]+"', 'android:versionName="%s"' % VN, s, count=1)
    elif rel == 'build.sh':
        # 版本号/SDK 已改为从 AndroidManifest.xml 读取（环境变量可覆盖），这里仅兼容旧版硬编码格式。
        s = re.sub(r'(VERSION_CODE="\$\{(?:DYTV|DOUYIN)_VERSION_CODE:-)[^}]*(\}")', lambda m: m.group(1) + VC + m.group(2), s)
        s = re.sub(r'(VERSION_NAME="\$\{(?:DYTV|DOUYIN)_VERSION_NAME:-)[^}]*(\}")', lambda m: m.group(1) + VN + m.group(2), s)
    if s != o:
        write(p, s)
        changed.append(rel)

# 3. Ignore signing property files regardless of prefix.
gi = os.path.join(root, '.gitignore')
if os.path.isfile(gi):
    s = read(gi)
    if '*signing.properties' not in s:
        s = s.rstrip('\n') + '\n*signing.properties\n'
        write(gi, s)
        changed.append('.gitignore')

# 4. Fix stale external log path in DEBUG.md (some Android 5.1 TVs cannot create it).
dbg = os.path.join(root, 'docs', 'DEBUG.md')
if os.path.isfile(dbg):
    s = read(dbg)
    old_block = '```\n/sdcard/Android/data/' + NEW_PKG + '/files/logs/dytv.log\n```\n\n日志超过 1MB 会自动轮转为 `dytv.log.1`。'
    new_block = ('日志落盘在应用私有目录，超过 1MB 自动轮转，重复错误自动节流；在部分 Android 5.1 电视上\n'
                 '外部目录不可写时会回退到内部目录，`adb shell` 无法直接读取。推荐按需通过局域网服务调用：\n\n'
                 '```sh\n'
                 'curl "http://<电视IP>:8899/api/log?lines=200&t=<令牌>"   # 最近运行日志\n'
                 'curl "http://<电视IP>:8899/api/crash?t=<令牌>"           # 最近一次崩溃堆栈\n'
                 '```\n\n'
                 '令牌获取：在电视打开「手机遥控与投屏」页，二维码下方地址中的 `t=` 参数即为本次访问令牌（也可在\n'
                 '「我的 → 设置 → 局域网服务」选择「更换令牌并开启」重置）。未带令牌或令牌错误会返回 `401`。\n'
                 '同一设置页可完全关闭局域网服务，关闭后不监听 8899–8909 端口，日志仍由应用自身写入。')
    if old_block in s:
        s = s.replace(old_block, new_block)
        write(dbg, s)
        if 'docs/DEBUG.md' not in changed:
            changed.append('docs/DEBUG.md')

left = []
for base in ('src', 'res', 'tools', 'docs', 'update'):
    for p in walk_text(os.path.join(root, base)):
        s = read(p)
        if any(o in s for o in OLD_PKGS):
            left.append(os.path.relpath(p, root))
for p in ('AndroidManifest.xml', 'README.md', 'build.sh'):
    if os.path.isfile(os.path.join(root, p)) and any(o in read(p) for o in OLD_PKGS):
        left.append(p)
if left:
    print('WARNING: leftover old package:', ', '.join(left), file=sys.stderr)
    sys.exit(1)
print('rebrand OK -> pkg=%s app=%s v%s (%s), %d files updated' % (NEW_PKG, APP, VN, VC, len(changed)))
PY
