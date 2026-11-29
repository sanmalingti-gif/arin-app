# G0DM0D3 Android integration status

This is an in-progress integration snapshot based on the supplied Arin and G0DM0D3 source archives.

## Implemented in this snapshot

- Added a dedicated G0DM0D3 entry in the Arin navigation drawer and a dedicated top-level screen.
- Bundled the original standalone G0DM0D3 HTML interface and its licence in Android assets.
- Preserved a copy of the supplied original G0DM0D3 project under `integrations/G0DM0D3-original/`.
- Added an Android WebView host for the original standalone interface.
- Added a separate native G0DM0D3 Manager screen.
- The Manager builds its available model list from Arin's saved provider credentials, saved Custom APIs and local/custom endpoints, using Arin's existing `Llm.stream` adapters.
- The Manager excludes the exact provider/model/API selection recorded for Arin's Chat tab; it does not automatically inherit Arin's Main Model.
- Added a separately selectable Manager brain, specialist worker selection, a Manager planning pass, parallel worker calls, response comparison and a Manager synthesis pass.
- Added editable Manager instructions/personas (Prompt Lab). These are prompt experiments only; provider-side safeguards remain under the provider's control.
- Kept modifications scoped to the G0DM0D3 navigation/screen and new G0DM0D3 code/assets. Existing protected markers pass.

## Not yet implemented / not verified

- The original standalone G0DM0D3 web page still contains its original provider assumptions (OpenRouter, Venice and its local OpenAI-compatible endpoint). The native Manager screen is the part connected to Arin's provider adapters in this snapshot; the original web page has not yet been transparently routed through every Arin provider.
- The original G0DM0D3 backend/server features have not all been ported to Android.
- Native Build, Update Arin, REA, GitHub and phone-test tool execution have not yet been connected to the G0DM0D3 Manager.
- Original website features need feature-by-feature integration tests; the presence of the original source is not proof that every server-backed feature works inside Android.
- No Android compilation or APK test has passed in this environment. `./gradlew :app:compileDebugKotlin --no-daemon` was blocked before compilation because `services.gradle.org` could not be resolved while downloading Gradle 8.14.3.
- No emulator/device test has been run.

## Safety and provider behaviour

The Prompt Lab permits custom system instructions and persona experiments. It does not promise or implement universal provider-safety bypass. Each model provider retains its own policies and access controls.

## Next integration work

1. Add an Arin-owned gateway contract so the original G0DM0D3 web UI can enumerate and invoke all configured Arin providers without exposing API keys to JavaScript.
2. Port/adapt the original server-backed G0DM0D3 routes and engine functions needed by the Android client.
3. Connect Manager-authorized Arin tools (Build, Update, REA, GitHub and phone testing) through explicit, scoped native actions and confirmation for consequential operations.
4. Add persistence for G0DM0D3 chats, model assignments, run logs and settings.
5. Run Gradle compilation, unit tests, GitHub Actions build, emulator tests and device verification.
