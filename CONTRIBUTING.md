# Development

The server is in Rust, the web app in Svelte, the desktop apps use Tauri (GTK 4 and libadwaita on Linux) and the Android app is Kotlin with Jetpack Compose.

```sh
(cd web && npm ci && npm run build)          # the server embeds web/dist
(cd server && NOTEHEIM_DATA=../data cargo run)   # http://localhost:8080
(cd server && cargo test)
(cd web && npm test)                         # needs a debug build of the server
(cd desktop && npm ci && npx tauri dev)      # Windows and macOS
(cd web && npm run build && cd ../desktop && cargo run)   # Linux, needs libadwaita-1-dev, libwebkitgtk-6.0-dev and libgstreamer1.0-dev
(cd android && ./gradlew :app:assembleRelease)
(cd android && ./gradlew :app:bundleRelease -Pplay)   # Google Play, without payments and its own updates
scripts/memory.sh noteheim                  # fails over 10 MB
```
