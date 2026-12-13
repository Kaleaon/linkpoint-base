# Agent & Contributor Guide (`linkpoint-base`)

## Local Verification Commands

Run these commands locally before opening or updating a pull request. They match the checks enforced by `.github/workflows/lint.yml`:

```bash
# Auto-format modified Kotlin and Gradle Kotlin script files
./gradlew spotlessApply

# Verify formatting against .editorconfig (strict, ratcheted from adoption commit)
./gradlew spotlessCheck

# Run Detekt static analysis across all 11 Kotlin Multiplatform source sets
./gradlew detekt

# Run all pre-commit hygiene and Kotlin guardrail hooks
pre-commit run --all-files
```

## Style & Static Analysis Guardrails

- **Code style**: `.editorconfig` codifies `kotlin.code.style=official` (`ktlint_official`) with 4-space indentation, LF line endings, final newlines, trimmed trailing whitespace, and a 120-character line limit for `.kt` and `.kts` files.
- **Spotless (`ktlint`)**: Configured in `build.gradle.kts` with `ratchetFrom` pinned to the pre-adoption commit so all new and modified files are checked strictly without reformatting untouched legacy files.
- **Detekt**: Configured in `build.gradle.kts` with `config/detekt/detekt.yml`, `config/detekt/baseline.xml`, and `ignoreFailures = false` covering all 11 source sets (`androidMain`, `appleMain`, `commonMain`, `commonTest`, `javaMain`, `jvmMain`, `jvmTest`, `linuxMain`, `mingwMain`, `nativeMain`, `posixMain`). Do not disable rules or set `ignoreFailures = true` to bypass new violations.
- **Protocol fixtures**: Preserve intentional literal tab characters inside multiline protocol string fixtures such as `src/commonTest/kotlin/app/linkpoint/core/inventory/NotecardParserTest.kt`.
