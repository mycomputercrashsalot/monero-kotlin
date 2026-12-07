#!/usr/bin/env python3
"""Compiles the known-answer suites of the post-quantum cryptography repository into the universal
test-vector format of the conformance program, which every runner of every language reads: one
JSON file per vector, the schema that docs/pq-conformance.md names. The output directory holds one
file per entry, named by the algorithm and the count.

usage: bin/pq_vectors.py <the .rsp suite> <the output directory> [the entries to take]
"""

import json
import os
import re
import sys


def main() -> None:
    if len(sys.argv) < 3:
        print(__doc__, file=sys.stderr)
        raise SystemExit(2)
    suite_path, out_dir = sys.argv[1], sys.argv[2]
    take = int(sys.argv[3]) if len(sys.argv) > 3 else 5
    # the algorithm the suite names: the file's own name carries it, the 768 the default
    algorithm = "ml-kem-1024" if "1024" in os.path.basename(suite_path) else "ml-kem-768"

    entries = re.findall(r'count = (\d+)\n(.*?)(?=count = \d+|\Z)', open(suite_path).read(), re.S)
    written = 0
    for count, body in entries:
        if written >= take:
            break
        fields = dict(re.findall(r'^(\w+) = ([0-9a-f]+)$', body, re.M))
        if not {"pk", "sk", "ct", "ss", "msg", "d", "z"} <= fields.keys():
            continue
        vector = {
            "algorithm": algorithm,
            "parameterSet": "768",
            "direction": "encapsulate-and-decapsulate",
            "input": {
                "publicKey": fields["pk"],
                "privateKey": fields["sk"],
                "message": fields["msg"],
            },
            "expected": {
                "ciphertext": fields["ct"],
                "sharedSecret": fields["ss"],
            },
            "failureMode": None,
            "provenance": {
                "source": "post-quantum-cryptography/KAT",
                "suite": os.path.basename(suite_path),
                "entry": f"count = {count}",
            },
        }
        name = f"{algorithm}-count-{int(count):04d}.json"
        with open(os.path.join(out_dir, name), "w") as handle:
            json.dump(vector, handle, indent=2)
            handle.write("\n")
        written += 1
    print(f"wrote {written} vectors of {algorithm} to {out_dir}")


if __name__ == "__main__":
    main()
