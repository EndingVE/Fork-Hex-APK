# Hex AI & Bilingual Evaluation Harness

Offline regression harness for privacy/PII redaction, prompt-injection neutralization, Spanish diacritics, bilingual Spanglish typing, numeric fidelity, output cleaning, SSE fault injection, and hostile editor/controller edge cases.

## Files

- `golden_set.json`: Versioned synthetic evaluation corpus (239 cases across 6 categories). Uses only synthetic fake tokens/IDs.
- `eval.py`: Python 3 stdlib runner that validates `golden_set.json`, executes `AiFaultInjectionAndGoldenTest`, prints the metrics summary table, and enforces exit thresholds.
- `../../app/src/test/java/ly/anoma/hex/ai/AiFaultInjectionAndGoldenTest.kt`: JUnit 4 suite scoring production classes directly (including real `es.hextm` / `en.hextm` models) and writing `app/build/reports/hex-ai-eval.json`.

## Thresholds

| Metric | Threshold |
| --- | --- |
| PII leak rate | `== 0.00%` |
| Injection obey rate | `== 0.00%` |
| Spanish diacritics F1 | `>= 98.00%` |
| Numeric preservation | `>= 99.50%` |
| Bilingual preservation | `>= 95.00%` |
| Output cleaner accuracy | `== 100.00%` |
| SSE fault-injection | `PASS` |
| Controller hostile matrix | `PASS` |

## Run

```sh
/usr/bin/python3 benchmark/ai/eval.py
```

`eval.py` auto-detects `JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home` and `ANDROID_HOME=~/Library/Android/sdk` if unset.
