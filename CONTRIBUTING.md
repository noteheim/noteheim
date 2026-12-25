# Development

The server is in Rust, the web app in Svelte, the desktop apps use Tauri and the Android app is Kotlin with Jetpack Compose.

```sh
(cd web && npm ci && npm run build)          # the server embeds web/dist
(cd server && NOTEHEIM_DATA=../data cargo run)   # http://localhost:8080
(cd server && cargo test)
(cd web && npm test)                         # needs a debug build of the server
(cd desktop && npm ci && npx tauri dev)
(cd android && ./gradlew :app:assembleRelease)
scripts/memory.sh noteheim                  # fails over 10 MB
```
