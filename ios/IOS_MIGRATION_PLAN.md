# Plano de migração Android → iOS (CyanBridge)

Objetivo: levar as funções do app Android (`android/CyanBridge/app`) para o app iOS (`CyanBridgeKMPHost`), reaproveitando as telas Compose compartilhadas (`shared/commonMain`) e implementando no iOS só o que é específico da plataforma.

Cada sprint tem 10 tarefas. Uma tarefa só é marcada como concluída quando:

- compila para simulador e iPhone (`CyanBridgeKMPHost` e `CyanBridgeKMPHost-Free`);
- foi testada no iPhone (e com os óculos, quando envolve hardware);
- não quebra o Android (as telas compartilhadas continuam com o comportamento padrão no Android).

## Situação inicial (30/09/2026)

| | Android | iOS |
|---|---|---|
| Código próprio da plataforma | ~95.700 linhas, 480 arquivos | ~2.500 linhas |
| Ações da tela Óculos (`GlassesDashboardAction`, 73 no total) | 66 tratadas | 12 tratadas |
| Controle dos óculos | SDK do fabricante (`glasses_sdk.aar`) | Bluetooth genérico, sem SDK |
| Telas compartilhadas ligadas | todas | Óculos, Pareamento, Conversas, Mídia, Plugins, Configurações, Aparência, Pro |

A causa principal da diferença é o controle dos óculos: o Android usa o SDK do fabricante e o iOS não usa o equivalente (`ios/QCSDK.framework`), que já está no repositório. Por isso a Sprint 1 começa por ele.

## Sprint 0 — Base para rodar no iPhone (concluída)

- [x] Configuração `Debug-Free` e schemes `QCSDKDemo-Free` / `CyanBridgeKMPHost-Free` para conta Apple gratuita (sem entitlements de Hotspot/Wi-Fi).
- [x] Conexão Wi-Fi manual no QCSDKDemo quando a conta não tem a entitlement de Hotspot.
- [x] Crash ao abrir: `NSLog` com argumentos variáveis no `PlatformLogger` do iOS.
- [x] Crash ao abrir: chave `CADisableMinimumFrameDurationOnPhone` exigida pelo Compose; `UILaunchScreen` para tela cheia.
- [x] Build do Kotlin bloqueada pelo "User Script Sandboxing" do Xcode no target do CyanBridge.
- [x] Framework Kotlin do iPhone passou a ser dinâmico (o estático impedia a instalação).
- [x] Examinar abre a tela de pareamento compartilhada (lista, tipo, conectar); Reconectar usa o último perfil salvo.
- [x] Barra de navegação duplicada nas abas Conversas, Mídia, Plugins, Configurações e na conversa aberta.
- [x] Acentos da tradução pt-BR compartilhada (231 textos) e rótulo "Ajustes" na barra.
- [x] App instalado e aberto no iPhone 13 de teste.

## Sprint 1 — SDK do fabricante e controles básicos dos óculos

Status: implementada; compila para iPhone e simulador e abre sem crash. Teste com os óculos pendente.

| # | Tarefa | Android (origem) | iOS (destino) |
|---|---|---|---|
| 1.1 | Linkar `QCSDK.framework` no `CyanBridgeKMPHost` sem afetar o QCSDKDemo | `glasses_sdk.aar` | build settings do target |
| 1.2 | Interface Kotlin `VendorGlassesBridge` (comandos + eventos) no `iosMain`, registrada pelo Swift | `LargeDataHandler`, `BleOperateManager` | `iosMain` |
| 1.3 | Implementação Swift com QCSDK; entregar o `CBPeripheral` conectado ao `QCSDKManager.addPeripheral` e remover ao desconectar | conexão do SDK | `QCSDKManager` |
| 1.4 | Detectar HeyCyan na lista de pareamento pelos UUIDs de serviço do SDK | `DeviceClassifier` | `QCSDKSERVERUUID1/2` |
| 1.5 | Bateria (consulta + atualização automática) | `RequestBattery` | `getDeviceBattery`, `didUpdateBatteryLevel` |
| 1.6 | Versão de firmware e hardware | `RequestVersion` | `getDeviceVersionInfoSuccess` |
| 1.7 | Tirar foto | `CapturePhoto` | `setDeviceMode(Photo)` |
| 1.8 | Gravar vídeo (iniciar/parar) | `ToggleVideo` | `setDeviceMode(Video/VideoStop)` |
| 1.9 | Gravar áudio (iniciar/parar) e contagem de mídia | `StartAudioRecording`, `RequestMediaCount` | `setDeviceMode(Audio/AudioStop)`, `getDeviceMedia` |
| 1.10 | Sincronizar hora ao conectar e reconectar automaticamente ao abrir o app | `SyncTime`, AutoPair | `setupDeviceDateTime` |

## Sprint 2 — Configurações dos óculos e transferência de mídia

Status: implementada; compila para iPhone e simulador. Galeria validada no simulador com arquivo de teste; teste com os óculos pendente.

Notas:
- 2.4: o Android usa `SetAiWakeWordRoute` só como preferência (voz ou imagem); o iOS faz o mesmo. A palavra de ativação do SDK (`setVoiceWakeup`) fica para a Sprint 3, junto das perguntas.
- 2.6: sem a entitlement de Hotspot (conta grátis), o app mostra SSID e senha e espera até 2 minutos a entrada manual, verificando por HTTP.
- 2.10: ao fim da sincronização, um alerta nativo pergunta se deve apagar dos óculos os arquivos já salvos.
- Bug corrigido junto: os registros de mídia guardavam o caminho absoluto, que muda quando o iOS reinstala ou atualiza o app.

| # | Tarefa | Android (origem) | iOS (destino) |
|---|---|---|---|
| 2.1 | Volume (ler e ajustar) | `RequestVolume` | `getVolume`, `setVolume` |
| 2.2 | Detecção de uso (óculos no rosto) | `SetWearingDetection` | `get/setWearingDetection` |
| 2.3 | Duração de vídeo e áudio | `SetVideoRecordingDuration`, `SetAudioRecordingDuration`, `RefreshRecordingSettings` | `setVideoInfo`, `setAudioInfo`, `getVideoInfo`, `getAudioInfo` |
| 2.4 | Palavra de ativação e modo de fala da IA | `SetAiWakeWordRoute` | `setVoiceWakeup`, `setAISpeekModel` |
| 2.5 | Modo transferência pelo SDK, entregando SSID/senha/IP ao fluxo compartilhado | `glassesControl([0x02,0x01,0x04])` | `openWifiWithMode(Transfer)`, `getDeviceWifiIP` → `configurePreparedHotspot` |
| 2.6 | Entrar no hotspot: automático na build paga, manual na Free (sem depender de `NEHotspotNetwork.fetchCurrent`) | Wi-Fi Direct | `NEHotspotConfiguration` / instruções manuais |
| 2.7 | Baixar `media.config` e arquivos com progresso | `startDataDownload()` | `IosMediaTransfer` |
| 2.8 | Salvar JPG/MP4 na Fototeca; OPUS → Ogg | MediaStore, wrapper Ogg | `PHPhotoLibrary`, código Kotlin compartilhado |
| 2.9 | Galeria de mídia sincronizada com miniaturas | `SyncedMediaGalleryActivity` | `SyncedMediaGalleryScreen` |
| 2.10 | Apagar mídia dos óculos após sincronizar (opcional) | — | `deleleteMedia`, `deleleteAllMedias` |

## Sprint 3 — Conversas, notas e perguntas à IA

Status: implementada; compila para iPhone e simulador e abre sem crash. Aba Conversas conferida no simulador; notas, anexos, voz e perguntas dos óculos precisam de teste no iPhone.

Notas:
- 3.5/3.7: as respostas são faladas pelo áudio atual (os óculos, quando conectados como fone Bluetooth) e ficam salvas na conversa "Glasses". A pergunta por voz grava uma janela fixa de 6 segundos, preferindo o microfone Bluetooth dos óculos.
- 3.6: a resposta falada só envia `setAISpeekModel` fora da fala (pensando antes de gerar, falando antes do primeiro trecho, parar 500 ms depois do fim); sem o STOP final os óculos ficam no modo IA e o botão da câmera para de reportar fotos. Só uma pergunta roda por vez: a nova cancela a anterior e espera a limpeza dela terminar.
- 3.5: a pergunta usada para as fotos é a "pergunta padrão da imagem" de Configurações, que agora é salva no iOS.
- 3.8: o modo do assistente fica salvo; os dois modos usam o relay CyanBridge no iOS até o provedor de IA personalizado ser ligado.
- 3.9: as cores dos balões alternam entre paletas prontas (o Android abre um seletor de cor).
- Qualidade da miniatura da imagem: a escolha fica salva, mas o SDK iOS não expõe esse ajuste.
- Sincronização de notas com o Obsidian continua só no Android.

| # | Tarefa | Android (origem) | iOS (destino) |
|---|---|---|---|
| 3.1 | Notas na aba Conversas (hoje `notes = emptyList()` no iOS) | `NotesRepository` | `IosNotesRepository` |
| 3.2 | Editor de notas | `NoteEditorActivity` | `NotesScreens` (compartilhada) |
| 3.3 | Anexar imagem na conversa | seletor de imagens | `PHPickerViewController` |
| 3.4 | Entrada por voz na conversa | gravação + `/transcribe` | `AVAudioRecorder` + relay |
| 3.5 | Pergunta por imagem a partir dos óculos | `TestImageQuestion` | `setDeviceMode(AIPhoto)`, `didReceiveAIChatImageData` → `/image-query` |
| 3.6 | Resposta falada (TTS) no áudio dos óculos | TTS Android | `AVSpeechSynthesizer` |
| 3.7 | Pergunta por voz pelo microfone dos óculos | `TestVoiceQuestion` | `AVAudioSession` (Bluetooth HFP) → `/voice-query` |
| 3.8 | Modo do assistente (Local / Pro) | `SelectAssistantMode` | relay |
| 3.9 | Aparência da conversa (balões, fundo) persistida | `ChatThreadActivity` | preferências iOS |
| 3.10 | Traduzir textos fixos em inglês ("Notes & Chats", "Chats", "Notes") | — | `composeResources` |

## Sprint 4 — Reuniões, gravações e Configurações

Status: implementada; compila para iPhone e simulador e abre sem crash. Boas-vindas conferida no simulador; reuniões, transcrição, importação e cofre precisam de teste no iPhone.

Notas:
- 4.1: a gravação usa o microfone Bluetooth dos óculos quando disponível e continua com a tela bloqueada (modo de fundo `audio`).
- 4.4/4.5: a transcrição envia o áudio inteiro ao relay; reuniões muito longas podem passar do limite do servidor. O resumo é feito pela IA do relay e salvo como nota de reunião.
- 4.6: o backup do iOS (chats e notas em JSON) é um formato próprio; ainda não é compatível com o backup do Android.
- 4.8: a "criptografia" do cofre no iOS era um XOR simples. Foi trocada por AES-256-GCM (CryptoKit) e PBKDF2-HMAC-SHA256 (CommonCrypto); a senha do cofre fica no Keychain como verificador PBKDF2. Nenhum dado usava a versão antiga.
- 4.9: os logs enviados são as últimas 500 linhas do log do app.
- 4.10: o idioma no iOS segue o sistema (Ajustes ▸ CyanBridge ▸ Idioma); as telas de onboarding com permissões do Android não se aplicam, porque o iOS pede cada permissão na hora do uso.

| # | Tarefa | Android (origem) | iOS (destino) |
|---|---|---|---|
| 4.1 | Captura de reunião em segundo plano | `MeetingCaptureService` | `AVAudioRecorder` + modo de fundo `audio` |
| 4.2 | Timer de reunião | `SelectMeetingTimer` | controller iOS |
| 4.3 | Lista de gravações e reprodução | `RecordingsListActivity` | `RecordingsScreen` + `AVAudioPlayer` |
| 4.4 | Transcrição e diálogo de transcrição | `/transcribe` | relay |
| 4.5 | Resumo de reunião | resumidor offline + relay | Kotlin compartilhado |
| 4.6 | Exportar e importar dados locais | `exportLocalData`, `importLocalData` | Share Sheet / `UIDocumentPicker` |
| 4.7 | Limpar dados; importar ChatGPT/Claude | `clearLocalData`, `importChatGptData`, `importClaudeData` | idem |
| 4.8 | Cofre de memória com frase secreta | `setVaultPassphrase`, `clearVaultPassphrase` | Keychain |
| 4.9 | Enviar logs de depuração | `/logs/submit` | relay |
| 4.10 | Idioma do app, boas-vindas e onboarding no primeiro uso | `WelcomeActivity`, `OnboardingFeatureActivity` | `WelcomeScreen`, `FeatureOnboardingScreen` |

## Sprint 5 — Plugins e atualização de firmware

Status: parcial. 5.1–5.6 e 5.10 implementadas; compilam e a aba Plugins foi conferida no simulador. 5.7–5.9 adiadas (ver notas). Teste dos plugins com os óculos pendente.

Notas:
- 5.1: o Walking Aid do Android usa um modelo de visão local; no iOS ele pede uma foto aos óculos a cada 8 segundos e a IA do relay descreve obstáculos, com aviso falado.
- 5.2/5.5/5.6/5.3: os plugins de fala usam reconhecimento de voz no próprio iPhone (`SFSpeechRecognizer`) com o microfone Bluetooth dos óculos. Um plugin roda por vez; o plugin ativo aparece como atalho na aba Óculos com o botão Parar.
- 5.3: tarefas vão para a nota "Errands"; as que têm horário viram notificações locais.
- 5.4: Local Agent e AutoDiary aparecem como "Somente Android". Auto Audio e Visual Diary saíram da lista do iOS.
- 5.7–5.9 adiadas: o catálogo de firmware exige login da conta (fora do plano junto com o pagamento), e gravar firmware nos dois chips sem teste em hardware pode inutilizar os óculos. A aba Óculos informa que a atualização continua no Android.
- 5.10: o catálogo da comunidade é de perfis do Tasker (só Android); no iOS a lista é só para consulta e publicar funciona.

Pagamento, assinatura Pro e cobrança ficam fora deste plano por decisão do produto.

| # | Tarefa | Android (origem) | iOS (destino) |
|---|---|---|---|
| 5.1 | Plugin Walking Aid | `WalkingAidService`, `WalkingAidChatActivity` | iOS |
| 5.2 | Plugin Live Caption Relay | `LiveCaptionRelayService` | iOS |
| 5.3 | Plugin Errand Brain (lembretes) | `ErrandBrainService`, `ErrandBrainReminderReceiver` | `UNUserNotificationCenter` |
| 5.4 | Catálogo de plugins nativos: ligar os viáveis no iOS e marcar os inviáveis | `CommunityPluginsActivity` | `CommunityPluginsScreen` |
| 5.5 | Plugin Meeting Spark Notes | `MeetingSparkNotesService` | iOS |
| 5.6 | Plugin Hands-Free Translator | `HandsFreeTranslatorService` | iOS |
| 5.7 | Verificar atualização de firmware | `/last-ota` | relay |
| 5.8 | Atualização de firmware por Wi-Fi e por Bluetooth, com progresso e cancelar | `RequestOtaFirmware`, `CancelOta` | `sendOTAFileLink`, APIs DFU do QCSDK |
| 5.9 | Pedido de patch de firmware | `SubmitFirmwarePatchRequest` | relay |
| 5.10 | Publicar plugin | `PublishPluginActivity` | `PublishPluginScreen` |

## Sprint 6 — Outros óculos e recursos avançados

Status: parcial. 6.1, 6.2, 6.4, 6.5 e 6.6 implementadas e compilando (simulador e iPhone); só 6.4 foi testada com os óculos. TuneBuds também foi portado (fora da tabela original). 6.3 não é possível no iOS.

Notas:
- 6.4: protocolo EyeVue portado para o código compartilhado, com testes. No iOS funcionam foto, vídeo, áudio, bateria, hora, detecção de uso, duração de gravação e perguntas por foto (AA15). A sincronização de mídia do EyeVue por Wi-Fi ainda não foi portada.
- Os óculos com SDK em Swift implementam `SdkGlassesBridge` (`shared/iosMain/.../ble/SdkGlassesBridge.kt`); `IosOtherGlasses.kt` liga TuneBuds, MoYoung, Meta, Mentra e Meizu à tela Óculos, com as mesmas seções do Android (`GlassesManagerGating`). Pendente: teste com cada par de óculos.
- 6.1/6.2 Meta: SDK `meta-wearables-dat-ios` 1.0.0 (Swift Package; exige iOS 17.2, por isso o app passou de 16.4 para 17.2). "Parear óculos Meta" abre o Meta AI para aprovar o CyanBridge (modo desenvolvedor, `MetaAppID` 0, retorno por `cyanbridge://`); depois a sessão abre sozinha. A câmera atende "Testar imagem" e "Testar voz", como o `capturePhotoOnce` do Android. Display e transmissão contínua não foram portados (o Android também os esconde da tela).
- 6.3 Meizu: não é possível. Depois do handshake BLE, os óculos só falam pelo relay RFCOMM (Bluetooth clássico), que apps iOS não abrem sem MFi. O cartão Meizu explica isso, e as perguntas por voz funcionam pelo áudio Bluetooth dos óculos (parear em Ajustes ▸ Bluetooth).
- 6.5 MoYoung: `CRPSmartGlasses.framework`, do mesmo pacote de onde vem o `.aar` do Android. Só existe para iPhone (arm64); baixar com `ios/scripts/fetch_moyoung_sdk.sh`, que também compila `SwiftProtobuf` e `AFNetworking` dinâmicos. Bateria, contagem de mídia, hora, versão e foto de IA para perguntas. A sincronização de mídia por Wi-Fi não foi portada (o Android também não a mostra na tela).
- 6.6 Mentra Live: `mentra-bluetooth-sdk-ios` 3.2.0-dev.227 (mesma versão do Android). "Parear Mentra" procura e conecta; o botão dos óculos faz uma pergunta com foto; a foto vem por BLE para um receptor local em 127.0.0.1, como no Android.
- TuneBuds: no iOS não há RFCOMM, mas o app AB Mate usa o serviço BLE `FDB3` (escrita `FF17`, notificação `FF18`) com os mesmos quadros. O protocolo e a sessão foram para o código compartilhado (`shared/devices/tunebuds`, com testes): foto, vídeo, áudio, bateria, armazenamento, contagem, hora, versão e foto de IA. A sincronização de mídia não foi portada: os óculos entram no hotspot do telefone, e apps iOS não criam hotspot.
- MemoMind não entrou: no Android o código está desligado (sem `DeviceClass`, adaptador nem tela; o adaptador ficou na branch arquivada `memomind-adapter`).
- **Atualização 2026-12-23 (2.6.4, escrito e compilado, ainda sem teste em iPhone ou óculos reais):** a sincronização de mídia do TuneBuds, EyeVue e MoYoung e a prévia ao vivo do EyeVue, HeyCyan e TuneBuds foram portadas pelo hotspot dos próprios óculos (o iOS não tem Wi-Fi Direct). O player usa RTSP/H.264 em código compartilhado e VideoToolbox, sem VLCKit. O que está abaixo e acima sobre isso é histórico. Lista de testes: `ios/TESTES_2.6.4.md`.
- 6.7 Prévia ao vivo: os óculos transmitem RTSP, que o player do iOS não abre; precisa de uma biblioteca externa (ex.: VLCKit).
- 6.8 Gemini Live: usa a cota da assinatura Pro, que ficou fora do plano junto com o pagamento.
- 6.9 IA local (estudo): viável. llama.cpp compila para iOS com aceleração Metal e LiteRT tem runtime iOS; o limite é memória (modelos de 1–3 B parâmetros quantizados cabem em iPhones com 6 GB+). Estimativa: sprint própria.
- 6.10: a importação de ChatGPT e Claude já está nas Configurações (4.7). Obsidian depende de acesso a pastas do app Arquivos e fica pendente.

## Testes automáticos das partes portadas

`./gradlew :shared:portabilityTest` roda `IosMigrationPortsTest` (protocolo EyeVue, conversão Ogg, classificador de aparelhos, importador ChatGPT/Claude e catálogo de plugins) e os testes do protocolo e da sessão TuneBuds. Esses testes compilam o código compartilhado fora do iOS, o que também confere que o Android continua compilando essa parte.

| # | Tarefa | Android (origem) | iOS (destino) |
|---|---|---|---|
| 6.1 | Meta Ray-Ban: pareamento e registro | MWDAT Android | SDK Meta Wearables para iOS |
| 6.2 | Meta: sessão, foto e transmissão | `Meta*` actions | idem |
| 6.3 | Meizu MYVU (verificar se o protocolo é só BLE) | `MeizuMyvuConnectionService` | CoreBluetooth |
| 6.4 | EyeVue (verificar protocolo) | `EyevueManager` | CoreBluetooth |
| 6.5 | MoYoung / W620 | `MoyoungW620Manager` | CoreBluetooth |
| 6.6 | Mentra Live | SDK Mentra | SDK Mentra iOS, se existir |
| 6.7 | Prévia ao vivo da câmera | `StartLivePreview` (RTSP) | player RTSP (ex.: VLCKit) |
| 6.8 | Gemini Live | `GeminiLiveActivity` | WebSocket + áudio iOS |
| 6.9 | Modelos de IA locais (estudo de viabilidade) | llama.cpp / LiteRT | llama.cpp para iOS ou MLX |
| 6.10 | Integrações de conhecimento | `KnowledgeIntegrationsActivity` | iOS |

## Fora do escopo (o iOS não permite)

| Função Android | Motivo |
|---|---|
| Pagamento, assinatura Pro e cobrança | Fora do plano por decisão do produto |
| Local Agent, AutoDiary (leitura da tela) | Depende do serviço de acessibilidade do Android |
| Tasker, TaskerNet | Não existe no iOS |
| Wi-Fi ADB (`RequestStartWifiAdbDebug`) | Não existe no iOS |
| TuneBuds por RFCOMM (`StartClassicBluetoothScan`) | Bluetooth Classic RFCOMM exige certificação MFi da Apple (o iOS usa o BLE `FDB3`) |
| Meizu MYVU (tela, notificações, teleprompter) | O relay do app é só RFCOMM |
| Wi-Fi Direct | O iOS entra no hotspot dos óculos no lugar |
| Encaminhar notificações de outros apps | O iOS não deixa um app ler notificações de outros |
| Guia de otimização de bateria | Conceito exclusivo do Android |
