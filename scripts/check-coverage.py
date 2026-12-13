"""Guard aggregate coverage and the business layer separately."""
import sys
import xml.etree.ElementTree as ET

stack = "--stack" in sys.argv[2:]
root = ET.parse(sys.argv[1]).getroot()
for name, node, floor in [
    ("server", root, 67 if stack else 35),
    ("service", root.find("package[@name='com/example/server/service']"), 70 if stack else 40),
]:
    counter = node.find("counter[@type='LINE']")
    covered = int(counter.get("covered"))
    total = covered + int(counter.get("missed"))
    print(f"{name} {covered}/{total} ({100 * covered / total:.2f}%)")
    if covered * 100 < floor * total:
        raise SystemExit(f"{name} requires at least {floor}% line coverage")
