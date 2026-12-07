// Aplica as personalizações do WorkHub ao projeto Android gerado por `tauri android init`.
// Pode ser executado várias vezes sem duplicar nada.
import fs from "node:fs";
import path from "node:path";

const root = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");
const appDir = path.join(root, "src-tauri/gen/android/app/src/main");

if (!fs.existsSync(appDir)) {
  console.error("gen/android não encontrado. Rode antes: npm run android:init");
  process.exit(1);
}

// 1) MainActivity.kt
function findFile(dir, name) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      const found = findFile(p, name);
      if (found) return found;
    } else if (entry.name === name) return p;
  }
  return null;
}
const activityPath = findFile(path.join(appDir, "java"), "MainActivity.kt");
if (!activityPath) throw new Error("MainActivity.kt não encontrado em gen/android");
const pkgLine = fs.readFileSync(activityPath, "utf8").match(/^package .+$/m)[0];
const template = fs.readFileSync(path.join(root, "android-overrides/MainActivity.kt"), "utf8");
fs.writeFileSync(activityPath, template.replace(/^package .+$/m, pkgLine));
console.log("✔ MainActivity.kt personalizado:", path.relative(root, activityPath));

// 2) AndroidManifest.xml: permissões de câmera/microfone para reuniões.
const manifestPath = path.join(appDir, "AndroidManifest.xml");
let manifest = fs.readFileSync(manifestPath, "utf8");
const additions = [
  '<uses-permission android:name="android.permission.CAMERA" />',
  '<uses-permission android:name="android.permission.RECORD_AUDIO" />',
  '<uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />',
  '<uses-feature android:name="android.hardware.camera" android:required="false" />',
  '<uses-feature android:name="android.hardware.microphone" android:required="false" />',
].filter((line) => !manifest.includes(line.match(/name="([^"]+)"/)[1] + '"'));
if (additions.length) {
  manifest = manifest.replace(/(\s*)<application/, (m, ws) => ws + additions.join(ws) + "\n" + m);
  fs.writeFileSync(manifestPath, manifest);
}
console.log(`✔ AndroidManifest.xml: ${additions.length} permissão(ões) adicionada(s)`);

// 3) Assinatura de release (usa gen/android/keystore.properties, se existir).
import os from "node:os";
const gradlePath = path.join(root, "src-tauri/gen/android/app/build.gradle.kts");
let gradle = fs.readFileSync(gradlePath, "utf8");
if (!gradle.includes('signingConfigs {')) {
  const signing = `
    signingConfigs {
        create("release") {
            val keystorePropertiesFile = rootProject.file("keystore.properties")
            if (keystorePropertiesFile.exists()) {
                val keystoreProperties = Properties()
                keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["password"] as String
                storeFile = file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["password"] as String
            }
        }
    }`;
  gradle = gradle.replace(/^android \{/m, (m) => m + signing);
  gradle = gradle.replace(/getByName\("release"\) \{/, (m) =>
    m + `\n            if (rootProject.file("keystore.properties").exists()) {\n                signingConfig = signingConfigs.getByName("release")\n            }`);
  fs.writeFileSync(gradlePath, gradle);
  console.log("✔ build.gradle.kts: assinatura de release configurada");
}
// Prefere a chave versionada em keys/; senão usa a de ~/.android-keys.
const repoProps = path.join(root, "keys/keystore.properties");
const homeProps = path.join(os.homedir(), ".android-keys/workhub-keystore.properties");
const genProps = path.join(root, "src-tauri/gen/android/keystore.properties");
const source = fs.existsSync(repoProps) ? repoProps : fs.existsSync(homeProps) ? homeProps : null;
if (source) {
  fs.copyFileSync(source, genProps);
  console.log("✔ keystore.properties copiado de", path.relative(root, source) || source);
}
