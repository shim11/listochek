const fs = require("node:fs");
const path = require("node:path");
const assets = path.join(__dirname, "../app/src/main/assets/catalog");
const target = path.join(__dirname, "catalog");
fs.mkdirSync(target, { recursive: true });
for (const file of ["base.tsv", "il.tsv", "categories.tsv"]) {
  fs.copyFileSync(path.join(assets, file), path.join(target, file));
}
