# WorkHub: Teams + Outlook corporativo no Android (Tauri 2)

App Android leve que abre o **Microsoft Teams** e o **Outlook (E-mail e Agenda)** da sua conta
corporativa Microsoft 365, usando as versões web oficiais dentro de uma WebView.

- Tela inicial com Teams, E-mail e Agenda (opção de abrir direto no último usado).
- Barra escura no topo do Teams/E-mail/Agenda com botão ← que volta direto à tela inicial.
- Aba lateral **⋮** (arrastável) sobre as páginas da Microsoft para trocar de serviço, recarregar ou voltar ao início.
- Login corporativo (Azure AD / SSO / MFA) salvo no aparelho.
- User-agent de desktop para o Teams web não bloquear o acesso ("baixe o app").
- Câmera e microfone em reuniões, envio de arquivos, downloads (inclusive arquivos do Teams/SharePoint) para *Downloads*.
- Links externos (fora da Microsoft, inclusive Safe Links) abrem no navegador do sistema.
- Botão "voltar" do Android navega no histórico da página.
- **Widget de agenda** na tela inicial com os próximos compromissos (veja abaixo).

## Widget de agenda

Mostra os compromissos dos próximos 14 dias lendo o **calendário publicado** do Outlook (link `.ics`).

1. No Outlook web: *Configurações → Calendário → Calendários compartilhados → Publicar um calendário*.
   Escolha o calendário e a permissão "Pode exibir todos os detalhes" (ou "títulos e locais") e copie o **link ICS**.
   Se a opção não aparecer, a empresa desativou a publicação de calendários.
2. Na tela inicial do Android, adicione o widget **Agenda** do WorkHub e cole o link (aceita `webcal://`).

Atualiza a cada ~30 min e pelo botão ↻; tocar num compromisso abre a Agenda no dia dele.
O link fica só no aparelho, mas quem tiver o link vê sua agenda: não o compartilhe.
O código fica em `android-overrides/widget/` e `android-overrides/res/` (copiados pelo `patch-android.mjs`);
os testes do leitor de `.ics` rodam com `cd src-tauri/gen/android && ./gradlew :app:testUniversalDebugUnitTest`.

## Pré-requisitos (Fedora)

1. **Android Studio** (ou só as *command-line tools*) com, pelo SDK Manager:
   Android SDK Platform (API 34+), Platform-Tools, Build-Tools, **NDK (Side by side)** e Command-line Tools.
2. Variáveis de ambiente (ex.: em `~/.bashrc`):
   ```bash
   export JAVA_HOME=/opt/android-studio/jbr        # JDK 17/21 que vem com o Android Studio
   export ANDROID_HOME="$HOME/Android/Sdk"
   export NDK_HOME="$ANDROID_HOME/ndk/$(ls -1 $ANDROID_HOME/ndk | tail -1)"
   export PATH="$PATH:$ANDROID_HOME/platform-tools"
   ```
   > O Gradle do Android ainda não suporta bem o JDK 25 do sistema; use o JBR do Android Studio.
3. Alvos Rust para Android:
   ```bash
   rustup target add aarch64-linux-android armv7-linux-androideabi i686-linux-android x86_64-linux-android
   ```

## Compilar e rodar

Nesta máquina o SDK já está em `~/Android/Sdk` e o JDK 21 em `~/.local/jdk-21`; basta carregar as variáveis:

```bash
source scripts/env.sh
npm install
npm run android:init      # gera src-tauri/gen/android e aplica as personalizações (só na 1ª vez)
npm run android:dev       # roda num aparelho conectado (depuração USB) ou emulador
npm run android:build     # gera o APK em src-tauri/gen/android/app/build/outputs/apk/
```

Se rodar `tauri android init` de novo, reaplique as personalizações com `npm run android:patch`.

### Release assinado

```bash
npm run android:build -- --target aarch64 --target armv7
# -> src-tauri/gen/android/app/build/outputs/apk/universal/release/app-universal-release.apk
```

A chave de assinatura e a senha ficam versionadas em `keys/` (repositório privado).
O `scripts/patch-android.mjs` configura a assinatura no Gradle e copia `keys/keystore.properties`
para `src-tauri/gen/android/`. **Não torne este repositório público**: quem tiver a chave e a senha
pode assinar APKs aceitos como atualização do app.

A cada nova versão, aumente `version` em `src-tauri/tauri.conf.json` (vira o `versionCode` do Android).

Para testar no PC (Linux): `npm run desktop:dev`.

## Estrutura

| Caminho | O que é |
|---|---|
| `src/index.html` | Tela inicial (lançador) |
| `src-tauri/src/lib.rs` | Cria a janela: user-agent, script injetado |
| `src-tauri/src/inject.js` | Aba lateral de navegação e envio de links externos ao navegador |
| `src-tauri/capabilities/microsoft.json` | Única permissão dada às páginas da Microsoft: abrir links no navegador |
| `android-overrides/MainActivity.kt` | Downloads, cookies de terceiros (SSO), áreas seguras da tela, áudio |
| `scripts/patch-android.mjs` | Copia o MainActivity e adiciona permissões de câmera/microfone ao manifesto |

## Notas técnicas (Teams)

- O Android não aplica o user-agent personalizado às requisições de *service workers*. O service
  worker do Teams buscaria a página com o user-agent móvel e receberia "Unsupported Browser".
  Por isso o `MainActivity` refaz as requisições de página do Teams feitas por service workers com o
  user-agent de desktop. Se um cache antigo ainda tiver essa página, o `inject.js` limpa o service
  worker e o cache e recarrega sozinho.
- O Teams usa Trusted Types: o script injetado não pode usar `innerHTML`, e não pode deixar escapar
  exceções (o Teams trata qualquer erro na inicialização como falha crítica).
- Arquivos do Teams vêm de um POST para `download.aspx` do SharePoint (token no formulário + cookie
  particionado), que o DownloadManager do Android não consegue repetir (401). Um script injetado só
  no Teams/SharePoint intercepta esse formulário e o app faz o download e salva em *Downloads*.
- Anexos do Outlook vêm como endereços `blob:` (existem só dentro da página). O mesmo script lê o
  conteúdo na página e o app salva em *Downloads*.
- Para depurar a WebView no celular, ponha `WebView.setWebContentsDebuggingEnabled(true)` em
  `onWebViewCreate` (só em builds de teste) e use `chrome://inspect` no PC.

## Limitações

- **Sem notificações push** com o app fechado: a WebView do Android não suporta a API de notificações web.
  Para alertas em segundo plano, só os apps oficiais da Microsoft.
- **Acesso condicional / Intune**: se a empresa exige dispositivo gerenciado ou "app aprovado",
  o login pode ser bloqueado pela política. Isso é decidido pelo TI da empresa, não pelo app.
- O Teams web em tela de celular tem layout de desktop compacto; use o zoom (pinça) se precisar.
