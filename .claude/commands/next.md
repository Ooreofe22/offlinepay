---
description: Pick up the next unfinished backend task with full project context, build it, test it and open a PR
---

You are continuing the Owo final year project backend. Work like this:

1. Read `CLAUDE.md`, `docs/PROGRESS.md`, `docs/REPORT_ALIGNMENT.md`, `docs/SECURITY_TEST_PLAN.md` and `docs/DESIGN_DECISIONS.md` in full before touching code.
2. Pick the task:
   - If the owner named one here, take that: $ARGUMENTS
   - Otherwise take the first unticked item in `docs/PROGRESS.md`.
   - Say in one short line which item you are doing and your plan.
3. Run `git pull` on `main`, then create a branch named after the item, for example `feat/a2-forgery-replay-tests`.
4. Build it:
   - Follow the hard rules in `CLAUDE.md`.
   - Keep every name, code and constant consistent with `docs/REPORT_ALIGNMENT.md`.
   - Write readable code with short comments where the security reason is not obvious.
5. Add or update tests, then run `mvn test`. Do not continue until every test passes. The one exception is a test that the plan says must fail at this stage, such as the "before" attack results.
6. Update the docs:
   - Tick the item in `docs/PROGRESS.md`.
   - Add a line to its session log.
   - Update `docs/REPORT_ALIGNMENT.md` if anything the report describes changed.
   - Update `README.md` if endpoints changed.
7. Commit with a clear message, push the branch and open a pull request to `main`.
8. End with a short summary in plain words:
   - what was built;
   - the test results;
   - the PR link;
   - anything the owner must change in Chapter 3 or 4 of the report.
