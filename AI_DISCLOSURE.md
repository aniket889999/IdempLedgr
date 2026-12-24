# AI disclosure

## Step 1 · TLA+ model

The project design and build plan were supplied by the project owner. Codex
authored the following files from that design.

- `model/PaymentLedger.tla`
- `model/Safe.cfg`
- `model/Broken.cfg`
- `check-model.sh`
- `.gitignore`
- `README.md`
- `AI_DISCLOSURE.md`

Codex ran TLC and saved the tool-generated counterexample in
`model/evidence/refund-on-not-found.txt`. The trace records an actual TLC run.
