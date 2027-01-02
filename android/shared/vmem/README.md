# Shared Android memory sources

Both `:app` and `:vmem` compile `src/main/kotlin` through their Android `sourceSets`. Keep package names and Room/AIDL contracts stable. The application-specific memory service and UI remain under `android/vmem`. Models and tokenizer assets remain in each application's assets directory.

Compile both applications after shared-source changes:

```powershell
gradle -p android :app:compileDebugKotlin :vmem:compileDebugKotlin
```
