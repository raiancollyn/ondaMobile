# Onda Mobile

Aplicativo Android do Onda, construído com Capacitor e uma ponte nativa inicial
para a futura camada de mídia.

## Estado atual

- projeto Capacitor Android;
- WebView carregando `https://onda.dpbr.net`;
- plugin nativo `OndaMedia` com ponte para o serviço de chamada;
- teste automático da ponte JavaScript ↔ Kotlin no `logcat`;
- APK debug instalável;
- área segura do Android aplicada ao conteúdo da WebView;
- `CallService` em primeiro plano, com notificação persistente e ação
  **Encerrar**;
- permissões de microfone, notificação e foreground service;
- plugin `OndaMedia` com `ping`, `startCall`, `startCallService` e
  `stopCallService`;
- SDK LiveKit Android 2.18.2;
- conexão nativa ao LiveKit e publicação do microfone;
- áudio da chamada mantido com o app em segundo plano.

Testado no aparelho:

```text
Xiaomi 2311DRK48G
Android 16 / API 36
arm64-v8a
```

Resultado da ponte nativa:

```text
OndaBridge: "{\"ok\":true,\"platform\":\"android\",\"version\":\"0.0.1\"}"
OndaCall: "Connected to LiveKit room and microphone enabled."
```

Teste de chamada realizado com um LiveKit local:

```text
Room: devtest
Participante: android-test
Track: TR_... (MICROPHONE, audio/red)
Estado: ACTIVE
Bitrate: ~48 kbps
Conexão: udp / EXCELLENT
```

Integração web → nativo validada em produção:

- a sala Blazor detecta o Capacitor Android;
- envia URL e token LiveKit ao plugin;
- a WebView não abre uma conexão de mídia duplicada;
- microfone nativo publicado;
- botão de microfone controla o serviço nativo;
- chamada continua em segundo plano;
- notificação com ações **Silenciar/Ativar** e **Encerrar**;
- presença renovada pelo serviço nativo;
- reconexão do LiveKit após troca de rede;
- wake lock parcial durante a chamada;
- tarjas nativas no topo e na base para as barras do sistema;
- seleção de alto-falante, auricular, Bluetooth e fone com fio;
- câmera nativa publicada na sala;
- escolha entre câmera frontal/traseira e lanterna, via CameraX;
- foreground service do tipo `camera` mantém a câmera ativa com a tela desligada;
- modo picture-in-picture ao sair do app, com foco no participante que está falando;
- vídeos remotos renderizados no app por uma conexão de vídeo separada;

Ainda não implementado:

- renderização de vídeo nativo na interface;
- compartilhamento de tela;
- indicador de “falando” alimentado pelo LiveKit nativo;
- controle de volume individual do áudio remoto nativo.

## Requisitos

- JDK 21;
- Android SDK com Platform 36, Build-Tools 36 e Platform-Tools;
- aparelho Android com depuração USB habilitada.

Caminhos usados neste ambiente:

```text
JAVA_HOME=C:\Users\raian\AppData\Local\Android\Jdk\jdk-21
ANDROID_HOME=C:\Users\raian\AppData\Local\Android\Sdk
```

## Comandos

```powershell
npm install
npx cap sync android
cd android
.\gradlew.bat assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Ou, na raiz:

```powershell
npm run build:debug
npm run install:debug
```

## Plugin nativo

```text
android/app/src/main/java/net/dpbr/onda/OndaMediaPlugin.java
```

Teste no `logcat`:

```powershell
adb logcat -s OndaBridge
```

O aplicativo injeta uma chamada ao plugin cerca de oito segundos após abrir.

## Configuração

O WebView está configurado em `capacitor.config.json` para carregar o site de
produção. Para apontar para outro servidor, altere `server.url`.

## Estrutura

```text
android/        projeto Android nativo
www/            fallback web local
capacitor.config.json
```

## Publicações

O workflow `.github/workflows/android.yml` compila o APK em cada push para
`main` (artefato debug) e publica uma release **assinada com a chave de release**
quando uma tag `v*` é enviada.

```powershell
git tag v0.2.18
git push origin v0.2.18
```

O APK da release é gerado por `assembleRelease` e falha se a chave de release
não estiver configurada — um APK debug nunca é publicado como versão.

## Atualizações no aplicativo

O app verifica a release mais recente do repositório `raiancollyn/ondaMobile`
a cada abertura do app. Se houver uma versão mais
nova:

1. mostra um diálogo com a versão disponível;
2. baixa o APK pelo `DownloadManager`;
3. abre o instalador do Android quando o download termina;
4. se a permissão de instalar apps desconhecidos estiver desligada, abre as
   configurações do Android para o usuário liberar.

O botão **Depois** ignora aquela versão até surgir uma release mais nova.

Antes de abrir o instalador, o app compara a assinatura do APK baixado com a da
versão instalada. Quando elas diferem (troca de keystore), o APK é copiado para
a pasta pública `Downloads` e o app mostra **Reinstalação necessária**, com o
botão **Desinstalar** e o nome do arquivo salvo, em vez de deixar o Android
exibir o erro genérico.

### Assinatura de release

O APK publicado usa uma chave de release própria. A chave **nunca** entra no
repositório: `android/keystore.properties` e os arquivos `*.jks`/`*.keystore`
estão no `.gitignore`, e o antigo `android/app/onda-debug.keystore` (chave debug
com senha pública, que servia como assinatura de produção) foi removido do
versionamento.

#### Criar a chave (uma vez, fora do repositório)

```powershell
New-Item -ItemType Directory -Force "$env:USERPROFILE\.onda\release"
keytool -genkeypair -v -keystore "$env:USERPROFILE\.onda\release\onda-release.jks" `
  -alias onda -keyalg RSA -keysize 4096 -validity 10000 -storetype PKCS12 `
  -storepass "SUA-SENHA" -keypass "SUA-SENHA" `
  -dname "CN=Onda, OU=Mobile, O=DPBR, L=Sao Paulo, ST=SP, C=BR"
```

Guarde o `.jks` e a senha fora do repositório e faça backup: sem eles não é
possível publicar atualizações. Evite `\`, `:`, `=` e `$` na senha para não
precisar de escape no `keystore.properties` e nos secrets.

#### Build local

Crie `android/keystore.properties` (ignorado pelo git):

```properties
storeFile=C:/Users/voce/.onda/release/onda-release.jks
storePassword=SUA-SENHA
keyAlias=onda
keyPassword=SUA-SENHA
```

```powershell
cd android
.\gradlew.bat assembleRelease
```

Sem esse arquivo, `assembleRelease` sai sem assinatura. `assembleDebug` usa a
chave debug padrão da máquina ou o `android/app/onda-debug.keystore` local, se
ele ainda existir.

#### GitHub Actions

Cadastre em **Settings → Secrets and variables → Actions**:

| Secret | Valor |
| --- | --- |
| `ONDA_KEYSTORE_B64` | keystore em base64 |
| `ONDA_KEYSTORE_PASSWORD` | senha do keystore |
| `ONDA_KEY_ALIAS` | `onda` |
| `ONDA_KEY_PASSWORD` | senha da chave (igual à do keystore em PKCS12) |

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\.onda\release\onda-release.jks")) | Set-Clipboard
```

```bash
base64 -w0 onda-release.jks
```

Uma build de tag exige os quatro secrets; sem eles o job falha em vez de
publicar um APK debug.

#### Migração para a nova chave

A v0.2.18 muda a assinatura. Quem tem uma versão anterior precisa
**desinstalar e instalar de novo** uma única vez — o app perde apenas o cookie
de identidade (nome e avatar voltam ao padrão). O texto da release no workflow
já avisa isso.

#### Checklist de publicação

1. Atualize `versionCode` e `versionName` em `android/app/build.gradle`.
2. `git tag vX.Y.Z` e `git push origin vX.Y.Z`.
3. Atualize `projetoOnda/wwwroot/updates/android.json` com `version` e a URL do
   asset `Onda-Android-vX.Y.Z.apk`.

### Manifesto de atualização do APK

O verificador consulta primeiro `https://onda.dpbr.net/updates/android.json`.
Ao publicar uma nova versão, atualize o arquivo `wwwroot/updates/android.json`
no projeto web com `version` e `url` do APK. Se o manifesto estiver fora do ar,
o app tenta a API de releases do GitHub como fallback.
