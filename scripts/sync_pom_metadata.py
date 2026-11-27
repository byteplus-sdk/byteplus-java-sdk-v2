#!/usr/bin/env python3
"""给全部子模块 POM 注入显式 url/scm。

背景：子 POM 仅靠 parent 继承 url/scm，发布到 Maven Central 的制品 POM
不含字面字段。本脚本把与根 POM 一致的 url/scm 块显式写入每个子 POM，
使发布制品自描述。

幂等：已存在同值 url/scm 的 POM 跳过；codegen 重新生成后可直接重跑。
仅管理 <url>/<scm> 两个元素，其余内容逐字节不动。
"""

import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPO_URL = "https://github.com/byteplus-sdk/byteplus-java-sdk-v2"
GIT_URL = "scm:git:https://github.com/byteplus-sdk/byteplus-java-sdk-v2.git"
DEVCONNECTION = "scm:https://github.com/byteplus-sdk/byteplus-java-sdk-v2.git"

SCM_BLOCK = """    <url>{repo_url}</url>
    <scm>
        <url>{git_url}</url>
        <connection>{git_url}</connection>
        <developerConnection>{dev}</developerConnection>
    </scm>
""".format(repo_url=REPO_URL, git_url=GIT_URL, dev=DEVCONNECTION)


def child_poms():
    return sorted(
        path / "pom.xml"
        for path in ROOT.iterdir()
        if path.is_dir() and path.name.startswith("byteplus-java-sdk-v2-")
        and (path / "pom.xml").is_file()
    )


def sync_one(pom_path):
    text = pom_path.read_text(encoding="utf-8")
    if REPO_URL in text and GIT_URL in text:
        return "skipped"

    if "<url>" in text or "<scm>" in text:
        raise SystemExit(
            "{}: existing url/scm differs from expected values; "
            "resolve manually before re-running".format(pom_path)
        )

    anchor = "</description>\n"
    if text.count(anchor) != 1:
        raise SystemExit(
            "{}: unexpected POM layout (single description anchor missing)".format(
                pom_path
            )
        )
    updated = text.replace(anchor, anchor + SCM_BLOCK, 1)
    pom_path.write_text(updated, encoding="utf-8")
    return "updated"


def main():
    counts = {"updated": 0, "skipped": 0}
    for pom_path in child_poms():
        counts[sync_one(pom_path)] += 1
    print(
        "[sync-pom] updated {updated}, already in sync {skipped}, "
        "total {total}".format(total=len(child_poms()), **counts)
    )


if __name__ == "__main__":
    sys.exit(main())
