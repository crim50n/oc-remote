# Contributing to OC Remote

Thank you for your interest in improving OC Remote. Contributions are welcome when they are focused, reviewable, and safe to integrate.

## Pull request scope

**One pull request must address no more than one new application feature, one bug fix, or one self-contained improvement.**

Here, a *feature* means a capability or behavior of the application—not an individual Kotlin function. Implementing one feature may legitimately require changes to multiple functions, classes, or files.

- Give each PR one clearly defined goal. Include only changes directly necessary to achieve it.
- Do not bundle independent features, unrelated bug fixes, UI changes, or general cleanup into the same PR.
- Submit broad refactoring, dependency upgrades, SDK/toolchain migrations, and formatting-only changes as separate PRs. Include them with a feature or fix only when they are strictly required for that work.
- Do not modify unrelated parts of the application “while you are there.”
- Split a large proposal into smaller, independently reviewable PRs. If there are dependencies between them, explain the order.
- Keep the commit history understandable. Avoid accumulating unrelated experiments or noisy work-in-progress commits.

A PR is not considered focused merely because all its changes fall under a broad label such as “UI/UX improvements.” Each independently useful change should normally have its own PR.

## Before submitting

1. Explain the specific problem or goal and the resulting application behavior.
2. Describe the implementation and any areas of the application it affects.
3. Include relevant tests and state what was tested (automated and/or manual).
4. Add before/after screenshots or recordings for visible UI changes.
5. Update documentation and translations when the change requires them.
6. Ensure the PR does not include incidental refactoring, unrelated dependency updates, or accidental file changes.

For substantial architectural changes or proposals affecting many parts of the app, open an issue for discussion before investing in implementation.

## Review and acceptance

Maintainers review each PR for scope, correctness, potential regressions, and consistency with the project's direction. A useful change is not automatically mergeable if it is bundled with unrelated work or cannot be reviewed safely.

Overly broad PRs may be closed without merging. Contributors are welcome to resubmit individual improvements as separate, focused PRs.
