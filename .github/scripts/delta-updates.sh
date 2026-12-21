#!/usr/bin/env bash
# 应用内差分更新的附件：新版本 M.m.p 为已公开的 M.(m-1).x、M.m.x 与最近五个已公开的版本各出一份
# piko-windows-<架构>-<新版本>-from-<旧版本>.zip，里面是补丁包每个文件以旧版对应文件为前缀字典的
# zstd 差分（--patch-from），客户端的还原见 UpdateManifest.kt 的 applyDelta 与 ZstdPatch.kt。
#
# 对应文件默认是同一路径。jar 名里的哈希取自 jar 的内容，改过的模块 jar 每次构建都换名，
# 同一路径找不到时按去掉哈希的名字在旧版里找唯一的一个，另写一个 <路径>.base 告诉客户端拿哪个
# 文件作字典。旧版里也找不到的文件按普通 zstd 压缩。
#
# 旧版清单里没有 zstd 的 DLL，说明它的客户端还不会用差分，跳过。跨度更大的升级走完整的 app.zip。
#
# 用法：delta-updates.sh <新版本> <输入 dist 目录> [架构...]。输入目录里要已有这些架构的 -app.zip，
# 不写架构时是 x64 与 arm64；可选 PIKO_DELTA_OUT 指定独立输出目录（默认写回输入 dist 目录）；需要 GH_TOKEN。
set -euo pipefail

version=$1
dist=$(cd "$2" && pwd)
mkdir -p "${PIKO_DELTA_OUT:-$dist}"
out_dir=$(cd "${PIKO_DELTA_OUT:-$dist}" && pwd)
shift 2
arches=${*:-x64 arm64}
work=$(mktemp -d "${RUNNER_TEMP:-/tmp}/piko-delta.XXXXXX")
trap 'rm -rf "$work"' EXIT

retry() {
    local attempt out_file
    out_file=$(mktemp "$work/retry.XXXXXX")
    for attempt in 1 2 3; do
        if "$@" > "$out_file"; then
            cat "$out_file"
            rm -f "$out_file"
            return 0
        fi
        echo "重试 ($attempt/3): $*" >&2
        sleep $((attempt * 2))
    done
    rm -f "$out_file"
    return 1
}

if [ -n "${PIKO_DELTA_BASES:-}" ]; then
    bases=$(tr -d '\r' <<< "$PIKO_DELTA_BASES")
else
    IFS=. read -r major minor _ <<< "$version"
    releases_json=$(retry gh api --paginate "repos/$GITHUB_REPOSITORY/releases")
    # 接口按发布先后从新到旧列出
    published=$(jq -r --arg self "$version" '
        .[] | select(.draft | not) | select(.prerelease | not) |
        .tag_name | ltrimstr("v") | select(. != $self)
    ' <<< "$releases_json" | tr -d '\r')
    # 原规则之外再并上最近五个已公开的版本，不限主版本：连续发大版本、次版本跳得快时，原规则选出的旧版太少，
    # 发 2.0.0 时只剩 2.0.x，甚至一个都没有，刚升到上一版的用户就都得下完整的补丁包
    bases=$( {
        awk -F. -v M="$major" -v m="$minor" '$1 == M && ($2 == m || $2 == m - 1)' <<< "$published"
        head -n 5 <<< "$published"
    } | awk 'NF && !seen[$0]++')
fi

extract_zip() {
    local archive=$1 dest=$2
    if command -v unzip >/dev/null 2>&1; then
        unzip -q "$archive" -d "$dest"
    elif command -v 7z >/dev/null 2>&1; then
        7z x -y -bd "-o$dest" "$archive" >/dev/null
    elif command -v python3 >/dev/null 2>&1; then
        python3 -m zipfile -e "$archive" "$dest"
    else
        python -m zipfile -e "$archive" "$dest"
    fi
}

create_stored_zip() {
    local out_zip=$1 src_dir=$2
    if command -v zip >/dev/null 2>&1; then
        (cd "$src_dir" && zip -q -r -D -0 "$out_zip" .)
    else
        local py=python3
        command -v python3 >/dev/null 2>&1 || py=python
        "$py" - "$out_zip" "$src_dir" <<'PY'
import os, sys, zipfile
out_zip, src_dir = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_STORED) as zf:
    for root, _, files in os.walk(src_dir):
        for name in sorted(files):
            full = os.path.join(root, name)
            rel = os.path.relpath(full, src_dir).replace(os.sep, "/")
            zf.write(full, rel)
PY
    fi
}

for arch in $arches; do
    mkdir -p "$work/new-$arch"
    extract_zip "$dist/piko-windows-$arch-$version-app.zip" "$work/new-$arch"
done

# 旧版里与 $1 对应的文件，相对 $2 目录；没有则输出空。
# 同一路径优先；否则 jar 名去掉 -<哈希> 后在同一目录里找，恰好一个才算。
# 余下部分必须全是十六进制：app/ui-desktop 的候选里不能混进 app/ui-desktop-jvm-1.0-<哈希>.jar 之类
base_of() {
    local file=$1 old=$2
    if [ -f "$old/$file" ]; then
        echo "$file"
        return
    fi
    [[ $file =~ ^(.*)-[0-9a-f]+\.jar$ ]] || return 0
    local stem=${BASH_REMATCH[1]} found="" candidate
    for candidate in "$old/$stem"-*.jar; do
        [ -f "$candidate" ] || continue
        [[ ${candidate#"$old/$stem"-} =~ ^[0-9a-f]+\.jar$ ]] || continue
        [ -z "$found" ] || return 0
        found=${candidate#"$old/"}
    done
    echo "$found"
}

delta() {
    local arch=$1 base=$2
    local prefix="piko-windows-$arch"
    local dir="$work/$arch-$base"
    local new="$work/new-$arch"
    local out="$out_dir/$prefix-$version-from-$base.zip"
    mkdir -p "$dir/old" "$dir/out"
    local assets
    assets=$(retry gh release view "v$base" --repo "$GITHUB_REPOSITORY" --json assets --jq '.assets[].name' | tr -d '\r')
    if ! grep -qxF "$prefix-$base-files.json" <<< "$assets" || ! grep -qxF "$prefix-$base-app.zip" <<< "$assets"; then
        echo "v$base 没有 $arch 的补丁包，跳过"
        return 0
    fi
    retry gh release download "v$base" --repo "$GITHUB_REPOSITORY" --dir "$dir" --clobber \
        -p "$prefix-$base-files.json" -p "$prefix-$base-app.zip"
    if ! grep -q '"app/resources/zstd/' "$dir/$prefix-$base-files.json"; then
        echo "v$base 的客户端不会用差分，跳过"
        return 0
    fi
    extract_zip "$dir/$prefix-$base-app.zip" "$dir/old"
    (cd "$new" && find . -type f -printf '%P\n') | while read -r file; do
        mkdir -p "$(dirname "$dir/out/$file")"
        local from
        from=$(base_of "$file" "$dir/old")
        # --long 开长距离匹配，旧文件里隔得很远的相同段也能引用。文件超过 128 MB 时 CLI 自行加大窗口；
        # 客户端用 ZSTD_decompressDCtx 一次性解码，不受流式解码的窗口上限约束。
        # 1.1.0 及更早的客户端用 zstd-jni，窗口上限 2^27，超出的文件解不开，退回完整补丁包
        if [ -n "$from" ]; then
            zstd -19 --long=27 -q --patch-from="$dir/old/$from" "$new/$file" -o "$dir/out/$file.zst"
            [ "$from" = "$file" ] || printf '%s' "$from" > "$dir/out/$file.base"
        else
            zstd -19 -q "$new/$file" -o "$dir/out/$file.zst"
        fi
    done
    # 已是 zstd，不再压缩；-D 不写目录条目
    create_stored_zip "$out" "$dir/out"
    echo "v$base -> v$version ($arch): $(stat -c %s "$out") 字节"
}
export -f delta base_of retry extract_zip create_stored_zip
export version dist out_dir work

# 每份差分里 AOT 缓存那一个文件就要压约一分钟，按核数并行
for base in $bases; do
    for arch in $arches; do
        echo "$arch $base"
    done
done | xargs -r -P "$(nproc)" -L 1 bash -euo pipefail -c 'delta "$0" "$1"'
