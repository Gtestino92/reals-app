---
apply: always
---

# Tests

- Prefer focused JVM tests under `app/src/test/java`. Compose rendering and instrumentation tests belong under `app/src/androidTest/java` and only when rendering/runtime behavior is the point of the change.
- Use fake APIs and existing test utilities before adding new test infrastructure.
- High-value tests cover DTO/domain mappers, API error mapping, pure lifecycle helpers, Home routing, coordinator action results, push handling and materially different mutation paths.
- Run the smallest relevant Gradle task with exact test filters, one Gradle invocation at a time, for example:

```bash
./gradlew --daemon --configuration-cache --build-cache --console=plain :app:compileLocalDebugKotlin
./gradlew --daemon --configuration-cache --build-cache --console=plain :app:testLocalDebugUnitTest --tests "com.reals.app.ExampleTest"
```

- Do not run the complete unit suite, every variant, `clean` or device tests as routine validation; CI runs the complete regression.
- Report exact commands and results. If tests were not run, say so and describe the verification performed.
