"""Guard line and branch coverage in the server and its business layer."""
import argparse
import xml.etree.ElementTree as ET


def check(root, stack):
    floors = {
        "server": (74, 53) if stack else (41, 32),
        "service": (78, 56) if stack else (45, 35),
    }
    failures = []
    for name, minimums in floors.items():
        node = root if name == "server" else root.find("package[@name='com/example/server/service']")
        for kind, floor in zip(("LINE", "BRANCH"), minimums):
            counter = None if node is None else node.find(f"counter[@type='{kind}']")
            if counter is None:
                failures.append(f"{name} missing {kind} counter")
                continue
            covered = int(counter.get("covered"))
            total = covered + int(counter.get("missed"))
            percent = 100 * covered / total if total else 0
            label = name if kind == "LINE" else f"{name} branches"
            print(f"{label} {covered}/{total} ({percent:.2f}%)")
            if not total or covered * 100 < floor * total:
                failures.append(f"{label} requires at least {floor}% coverage")
    if failures:
        raise SystemExit("\n".join(failures))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report")
    parser.add_argument("--stack", action="store_true")
    args = parser.parse_args()
    check(ET.parse(args.report).getroot(), args.stack)
