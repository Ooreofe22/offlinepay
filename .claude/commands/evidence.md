---
description: Run the attack suite and benchmarks and write the results the report needs
---

Produce the evidence for Chapter 4 of the final year report.

1. Read `CLAUDE.md`, `docs/SECURITY_TEST_PLAN.md` and `docs/REPORT_ALIGNMENT.md`.
2. Run the attack tests and write the results file. Use `docs/results/attack-results-before.md` or `attack-results-after.md`, whichever the owner names here: $ARGUMENTS. If nothing is named, ask.
   - Use one row per attack (1 to 19).
   - Columns: attack, expected result, actual result, pass or fail, STRIDE category.
   - Mark attack 13 as manual, done on real phones.
   - Add the detection rate (attacks stopped ÷ attacks attempted × 100).
3. If the benchmark tests exist, run them and write `docs/results/performance.md`.
   - Give the mean, standard deviation, minimum and maximum for each metric.
   - Record the machine used (CPU, RAM, OS, Java version).
4. Commit the results on a branch and open a pull request. Do not change application code in this command.
