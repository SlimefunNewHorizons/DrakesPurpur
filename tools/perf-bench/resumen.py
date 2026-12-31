"""Resume resultados.tsv de run.sh: mediana [min-max] y n por variante y metrica (tabla Markdown)."""
import statistics
import sys

data, variants = {}, []
for line in open(sys.argv[1], encoding="utf-8"):
    variant, metric, value = line.rstrip("\n").split("\t")
    if metric == "fin" or variant == "pregen":
        continue
    if variant not in variants:
        variants.append(variant)
    data.setdefault(metric, {}).setdefault(variant, []).append(float(value))
print("| Metrica | " + " | ".join(variants) + " |\n|---|" + "---|" * len(variants))
for metric, by in data.items():
    cells = [f"{statistics.median(v):.2f} [{min(v):.2f}-{max(v):.2f}] n={len(v)}" if (v := by.get(x)) else "-" for x in variants]
    print(f"| {metric} | " + " | ".join(cells) + " |")
