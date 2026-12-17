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

Features: remembered game folder, multi-mod install queue with
automatic dependency ordering, conflict warnings before installing,
enable/disable mods without deleting, backup/restore of all mods to a
single zip, game-folder and free-space checks, mod search and details,
update notice, shareable session log, real progress bar, disk-backed
resource index (fast repeat installs, low memory), automatic
PT-BR/English UI following the phone language.

---

# ROTTR Mod Importer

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
`~/workspace/keystores-backup/rottr-mod-importer.keystore`
(senha no arquivo ao lado; nunca apagar keystores).

## Verificação (JVM)

`CoreTest` gera os dois mods conhecidos a partir do subconjunto
update3+endurance e compara com `~/workspace/rottr-mods/output/`:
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

## v1.7 — conflitos, ativar/desativar, backup e mais

- **Aviso de conflito:** antes de instalar, compara os recursos que o
  mod novo substitui com os recursos que vivem nos pacotes dos mods
  já ativados; se houver sobreposição (mesma roupa), mostra diálogo
  nomeando o mod conflitante (instalar mesmo assim / cancelar).
  Dependências que fornecem recursos diferentes não disparam o aviso
  (verificado no par base+dependente conhecido: 0 sobreposição;
  duplicado detecta os 51 recursos).
- **Ativar/desativar sem apagar:** interruptor por mod; desativado
  renomeia o par `_mod` para `.tiger.disabled`/`.nfo.disabled` (o jogo
  não carrega), reativar restaura. Version/package de mods desativados
  continuam reservados no cálculo do próximo install, então reativar
  depois não colide com mods instalados enquanto estava desativado.
- **Backup/restauração:** exporta todos os mods (ativados e
  desativados, com manifesto de ordem/estado) num único
  `rottr-mods-backup-AAAAMMDD-HHMM.zip` em Download; restaurar valida
  o conteúdo (só arquivos `_mod` + manifesto), pede confirmação e
  grava na pasta do jogo preservando estado e ordem.
- **Ordem automática de dependências:** a fila é extraída e analisada
  antes de instalar; referências externas dos arquivos do mod são
  cruzadas com os recursos que cada mod da fila fornece, e
  dependências instalam primeiro (ordem estável; ciclo mantém a ordem
  escolhida e avisa no registro).
- **Verificação da pasta do jogo:** antes de instalar/restaurar,
  confere se é mesmo a pasta `game` (ROTTR.exe e/ou pares bigfile
  .nfo/.tiger) e se há espaço livre suficiente (estimativa 2× o
  tamanho dos mods + 64 MB), com erro claro e localizado. Aviso
  também ao selecionar/restaurar a pasta.
- **Informações e busca:** cada mod da lista mostra tamanho, data,
  nº de coleções e de recursos, estado ativado/desativado; campo de
  busca filtra a lista.
- **Aviso de versão nova:** confere a release mais recente em
  github.com/Unknown15u/rottr-mod-importer ao abrir e mostra faixa
  discreta clicável se houver versão maior; offline = silêncio.
  (Permissões INTERNET/ACCESS_NETWORK_STATE adicionadas.)
- **Erros 100% localizados:** mensagens das camadas inferiores
  (Core/AndroidFolders) passam pelo dicionário `Msg` PT-BR/EN
  conforme o idioma do celular; sem texto em português hardcoded.
- **Compartilhar registro:** botão no cartão do registro abre a
  folha de compartilhamento do Android com o log da sessão.
- Sem dependências novas; lógica de geração inalterada e verificada
  na JVM com `-Xmx256m` (51/58 e 11/12, 50/26 coleções, 512/120 usos,
  tamanhos idênticos às referências) + testes novos de localização,
  ordenação, manifesto, ativar/desativar, informações e validação.
