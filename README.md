# ROTTR Mod Importer

Open-source (MIT) Android app that imports Rise of the Tomb Raider
outfit mods in ROTTR Mod Manager / TrRebootModTools format (`.7z`/`.zip`)
directly on the phone, generating `bigfile._mod.<name>.000.000.tiger` +
`.nfo` into the game folder. No PC needed; original game archives are
never modified.

**Companion fork:** [Unknown15u/rise-of-the-tomb-raider-android-aot](https://github.com/Unknown15u/rise-of-the-tomb-raider-android-aot)
— that fork keeps the game folder in `Android/media/com.rottr.android/game`,
which this app can access directly without Shizuku. With the original
port (game folder under `Android/data/...`), this app still works via
the optional Shizuku mode or by exporting generated mods to Download
for manual copying. Latest APK: see this repo's Releases.

Features: remembered game folder, multi-mod install queue, real
progress bar, disk-backed resource index (fast repeat installs, low
memory), installed-mod list with removal, automatic PT-BR/English UI
following the phone language.

---

App Android separado (Kotlin) que importa mods do Rise of the Tomb Raider
no formato ROTTR Mod Manager / TrRebootModTools (.7z ou .zip com
.tr10modeldata/.tr10dtp/.tr10material/.dds), gerando
`bigfile._mod.<nome>.000.000.tiger` + `.nfo` na pasta do jogo.
Nunca escreve nos arquivos originais (só arquivos `_mod` novos;
descritores de mods anteriores podem ser reescritos no lugar, como o
gerenciador original faz).

## Uso

1. **Caminho principal (sem Shizuku):** toque em "Escolher pasta do jogo"
   e selecione `Android/media/com.rottr.android/game` no seletor.
   O app lê os .tiger/.nfo e escreve os _mod direto lá.
2. Escolha o arquivo do mod (.7z ou .zip) e toque em "Instalar mod".
   Mods dependentes: instale na ordem (base primeiro); cada instalação
   enxerga os mods anteriores e usa version/package = maior existente + 1.
3. A lista mostra os mods instalados, com botão Remover (apaga só o _mod).

Fallbacks:
- **Shizuku (opcional):** para a pasta antiga
  `Android/data/com.rottr.android/files/game`, bloqueada para apps comuns.
  Usa um UserService do Shizuku para ler/escrever direto lá.
- **Exportar para Download:** copia os _mod gerados para
  `Download/ROTTR-Mods`, para mover manualmente com o gerenciador de arquivos.

Ícones de menu que não são encontrados nas coleções geram apenas aviso
(ficam os originais), igual ao comportamento conhecido dos pacotes gerados
no PC.

## Código

- `app/src/main/java/com/kronos/rottrmodimporter/Core.kt` — lógica pura
  (port do `rottr_mod_install.py`, que porta o TrRebootModTools):
  Archive/ArchiveSet/ResourceCollection/ResourceUsageCache/ModInstaller,
  conversão DDS, referências externas. Sem dependência de Android.
- `AndroidFolders.kt` — acesso a arquivos via SAF e via Shizuku
  (UserService + ParcelFileDescriptor, leitura/escrita aleatória com Os.pread/pwrite).
- `MainActivity.kt` — interface PT-BR, extração .7z (Apache Commons
  Compress + XZ) e .zip, progresso e erros em PT-BR.
- `app/src/main/assets/ROTR_PC_Release.list` — lista de nomes de coleções
  (hash -> caminho .drm), do TrRebootModTools.

## Build

Arquivos Gradle estão no projeto, mas nesta VM o daemon do Gradle é morto
antes de responder, então o APK entregue foi compilado com
`./build-apk.sh` (aapt2 + kotlinc + d8 + zipalign + apksigner, dependências
em `/var/tmp/deps`). Assinatura com
sua própria keystore (variáveis `KEYSTORE`/`KEYSTORE_PASS_FILE`; nunca commite keystore nem senha).

## Verificação (JVM)

`CoreTest` gera os dois mods conhecidos a partir do subconjunto
update3+endurance e compara com a saída de referência local (`ROTTR_TEST_BASE`):
contagens idênticas (51/58 e 11/12 recursos, 50 e 26 coleções,
512 e 120 usos substituídos), .nfo idênticos, tamanhos dos .tiger
idênticos, recursos descomprimidos e descritores externos idênticos.
O SHA-256 do .tiger difere apenas pela implementação de deflate
(Java vs zlib do Python); o conteúdo descomprimido é o mesmo.

Não testado ainda no aparelho: SAF na pasta media, Shizuku e desempenho
com a pasta completa do jogo (o mapeamento de coleções pode demorar
alguns minutos na primeira instalação de cada sessão).

## v1.3 — velocidade e progresso

- Barra de progresso horizontal com porcentagem e etapa atual
  (extraindo, carregando, varrendo, localizando, referências, gerando,
  gravando), alimentada por contagens reais (arquivos/bytes/coleções/
  recursos), monotônica.
- Índice de uso de recursos persistente em
  `filesDir/usage-index-cache.bin` (varints + dicionário de coleções),
  invalidado por nome+tamanho+data dos arquivos não-mod; instalações
  seguintes reutilizam o índice e só re-varrem os mods instalados.
- Varredura de coleções em paralelo (até 4 threads, merge na ordem
  original — índice idêntico), abertura de archives em paralelo,
  escrita de recursos em uma única chamada (buffers grandes no SAF),
  metadados SAF em cache.
- Correção crítica: o APK anterior não incluía commons-io/lang3/codec,
  transitivas do Commons Compress; `SevenZFile` morria com
  NoClassDefFoundError (Error, não Exception) e a tela ficava parada em
  "Extraindo…". Dependências incluídas e instalação captura Throwable.

## v1.4 — memória (índice em disco)

- Correção do OutOfMemoryError com a pasta completa do jogo: o índice
  de usos (só update3+endurance já são ~181 mil recursos e ~5 milhões
  de usos) não fica mais em mapas Kotlin na RAM. Ele é construído em
  streaming (uma coleção por vez, chunks de ordenação de tamanho fixo
  em disco) e consultado via arquivo mapeado em memória (mmap,
  fora do heap), com as mesmas regras de descarte por locale.
- Caches internos reduzidos: coleções 16 MB, recursos 16 MB, recursos
  convertidos do mod 24 MB (antes 128+128 MB e sem teto).
- Verificação JVM com `-Xmx256m`: os dois mods conhecidos idênticos às
  referências (51/58 e 11/12, 50/26 coleções, 512/120 usos, tamanhos
  idênticos); memória usada ~9 MB após carregar e ~42 MB após
  instalar. Carregamento do subconjunto também passa com `-Xmx128m`.
- O arquivo de índice em disco tem ~80 MB no subconjunto
  update3+endurance (16 bytes por uso); na pasta completa ele é maior,
  proporcional ao número de usos, mas o uso de heap não cresce com ele.

## v1.6 — ícone/fundo temáticos, pasta lembrada, fila de mods

- Ícone novo (arte original: escaladora com arco e picareta, lua,
  picos de gelo) em adaptive icon + mipmaps legados; fundo da tela
  principal com a mesma arte (montanhas, aurora, ruínas) sob overlay
  escuro, cartões levemente translúcidos. Arte gerada por
  `tools/make_art.py`; prévia por `tools/make_preview.py`.
- Pasta do jogo lembrada entre aberturas: URI salva em
  SharedPreferences + permissão persistente do SAF; ao abrir, valida
  a permissão e restaura já como "Pasta pronta" (se revogada, volta a
  pedir seleção, sem crash). Trocar de pasta libera a permissão antiga.
- Seleção múltipla de mods (EXTRA_ALLOW_MULTIPLE): fila numerada na
  tela, instalação em ordem reaproveitando o índice em disco,
  progresso "Mod X de Y" + barra por mod, erro em um mod não para a
  fila; resumo final no registro. Um arquivo só continua funcionando.
- Lógica de instalação/remoção (Core.kt) inalterada.

## Open source / building

This app is open source under the MIT License (see `LICENSE`).
Full source is in this folder; no keystore or password is included —
use your own signing key.

### Option A: Gradle / Android Studio
Open this folder in Android Studio (or use a Gradle wrapper of your
choice) and build the `app` module. Dependencies (see
`app/build.gradle.kts`): AndroidX DocumentFile 1.0.1, Apache Commons
Compress 1.27.1, XZ for Java 1.10, Shizuku api/provider 13.1.5
(optional fallback only), Kotlin stdlib. minSdk 29, targetSdk 35.

### Option B: manual build (`build-apk.sh`)
Drives aapt2 + kotlinc + d8 + zipalign + apksigner directly, no Gradle
daemon needed. Requirements:
- JDK 17 (`JAVA_HOME`), Android SDK with build-tools 36.0.0 and
  platform android-36 (`ANDROID_HOME`), `kotlinc` on PATH.
- Dependency jars/AARs in `$DEPS` (default `/var/tmp/deps`):
  kotlin-stdlib-2.0.21.jar, annotations-13.0.jar,
  commons-compress-1.27.1.jar, commons-io-2.16.1.jar,
  commons-lang3-3.16.0.jar, commons-codec-1.17.1.jar, xz-1.10.jar,
  documentfile-1.0.1.aar, and Shizuku api/aidl/provider 13.1.5 AARs.
  (commons-io/lang3/codec are required transitives of Commons Compress;
  without them SevenZFile fails at runtime.)
- Signing: set `KEYSTORE` and `KEYSTORE_PASS_FILE` to your own
  keystore/password file (defaults under `~/.android/`; a new keystore
  is generated on first run if missing). Never commit either file.
- Output APK path: `OUT_APK` (default `./ROTTR-Mod-Importer.apk`).

Run: `./build-apk.sh`
