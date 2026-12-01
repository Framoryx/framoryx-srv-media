import argparse
from decimal import Decimal
from pathlib import Path
import xml.etree.ElementTree as ET


def verify(path, minimum=Decimal("0.80")):
    root = ET.parse(path).getroot()
    counters = [node for node in root.findall("counter") if node.get("type") == "LINE"]
    if root.tag != "report" or len(counters) != 1 or not root.findall("package/class"):
        raise ValueError("Relatório JaCoCo não contém classes e contador global de linhas.")
    covered = int(counters[0].attrib["covered"])
    missed = int(counters[0].attrib["missed"])
    if min(covered, missed) < 0 or covered + missed == 0:
        raise ValueError("Contagem de linhas ausente ou inválida.")
    ratio = Decimal(covered) / Decimal(covered + missed)
    if ratio < minimum:
        raise ValueError(f"Cobertura de linhas {ratio:.2%} inferior a {minimum:.0%}.")
    return covered, missed, ratio


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("report", type=Path)
    args = parser.parse_args()
    try:
        covered, missed, ratio = verify(args.report)
    except (OSError, ValueError, KeyError, ET.ParseError) as error:
        parser.exit(1, f"Falha no gate de cobertura: {error}\n")
    print(f"Cobertura global: {ratio:.2%} ({covered} linhas cobertas; {missed} não cobertas).")


if __name__ == "__main__":
    main()
