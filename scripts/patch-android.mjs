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
// Prefere a chave local em keys/ (fora do git); senão usa a de ~/.android-keys.
const repoProps = path.join(root, "keys/keystore.properties");
const homeProps = path.join(os.homedir(), ".android-keys/workhub-keystore.properties");
const genProps = path.join(root, "src-tauri/gen/android/keystore.properties");
const source = fs.existsSync(repoProps) ? repoProps : fs.existsSync(homeProps) ? homeProps : null;
if (source) {
  fs.copyFileSync(source, genProps);
  console.log("✔ keystore.properties copiado de", path.relative(root, source) || source);
}

// 4) Ícone do app: o `tauri android init` deixa o ícone padrão do Tauri; copia o gerado por
// `npm run icons` (src-tauri/icons/android, com a margem do ícone adaptativo).
function copyBinaryTree(src, dst) {
  for (const entry of fs.readdirSync(src, { withFileTypes: true })) {
    const s = path.join(src, entry.name), d = path.join(dst, entry.name);
    if (entry.isDirectory()) { fs.mkdirSync(d, { recursive: true }); copyBinaryTree(s, d); }
    else fs.copyFileSync(s, d);
  }
}
copyBinaryTree(path.join(root, "src-tauri/icons/android"), path.join(appDir, "res"));
console.log("✔ Ícone do app copiado de src-tauri/icons/android");

// 5) Widget de agenda (calendário publicado do Outlook, .ics).
const pkg = pkgLine.replace(/^package\s+/, "").trim();
const activityDir = path.dirname(activityPath);
const widgetSrc = path.join(root, "android-overrides/widget");
for (const name of fs.readdirSync(widgetSrc).filter((n) => n.endsWith(".kt"))) {
  const code = fs.readFileSync(path.join(widgetSrc, name), "utf8").replace(/^package .+$/m, pkgLine);
  fs.writeFileSync(path.join(activityDir, name), code);
}
// Testes de unidade do leitor de .ics (rodam na JVM: ./gradlew :app:testUniversalDebugUnitTest).
const testSrc = path.join(root, "android-overrides/test");
if (fs.existsSync(testSrc)) {
  const testDir = path.join(root, "src-tauri/gen/android/app/src/test/java", ...pkg.split("."));
  fs.mkdirSync(testDir, { recursive: true });
  for (const name of fs.readdirSync(testSrc).filter((n) => n.endsWith(".kt"))) {
    const code = fs.readFileSync(path.join(testSrc, name), "utf8").replace(/^package .+$/m, pkgLine);
    fs.writeFileSync(path.join(testDir, name), code);
  }
}
// Recursos (layouts, textos, cores, ícones). __PACKAGE__ vira o pacote do app.
function copyTree(src, dst) {
  for (const entry of fs.readdirSync(src, { withFileTypes: true })) {
    const s = path.join(src, entry.name), d = path.join(dst, entry.name);
    if (entry.isDirectory()) { fs.mkdirSync(d, { recursive: true }); copyTree(s, d); }
    else fs.writeFileSync(d, fs.readFileSync(s, "utf8").replaceAll("__PACKAGE__", pkg));
  }
}
copyTree(path.join(root, "android-overrides/res"), path.join(appDir, "res"));

manifest = fs.readFileSync(manifestPath, "utf8");
if (!manifest.includes("AgendaWidgetProvider")) {
  const widgetManifest = `
        <!-- Widget de agenda -->
        <receiver
            android:name=".AgendaWidgetProvider"
            android:exported="false"
            android:label="@string/agenda_widget_label">
            <intent-filter>
                <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
            </intent-filter>
            <meta-data
                android:name="android.appwidget.provider"
                android:resource="@xml/agenda_widget_info" />
        </receiver>

        <activity
            android:name=".AgendaConfigActivity"
            android:exported="true"
            android:label="@string/agenda_config_title">
            <intent-filter>
                <action android:name="android.appwidget.action.APPWIDGET_CONFIGURE" />
            </intent-filter>
        </activity>
`;
  manifest = manifest.replace(/(\s*)<\/application>/, (m) => widgetManifest + m);
  fs.writeFileSync(manifestPath, manifest);
}
console.log("✔ Widget de agenda: código, recursos e AndroidManifest.xml");

gradle = fs.readFileSync(gradlePath, "utf8");
if (!gradle.includes("androidx.work:work-runtime")) {
  // java.time no Android 7 (minSdk 24) precisa do desugaring.
  gradle = gradle.replace(/compileOptions \{/, (m) => m + "\n        isCoreLibraryDesugaringEnabled = true");
  gradle = gradle.replace(/^dependencies \{/m, (m) => m + `
    implementation("androidx.work:work-runtime:2.11.2")
    implementation("androidx.core:core-remoteviews:1.1.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")`);
  fs.writeFileSync(gradlePath, gradle);
  console.log("✔ build.gradle.kts: dependências do widget");
}
