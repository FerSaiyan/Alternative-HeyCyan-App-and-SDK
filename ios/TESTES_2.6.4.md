# CyanBridge 2.6.4 no iPhone: build e testes

Nada disto rodou ainda em um iPhone ou em óculos reais. A ordem é de prioridade. Depois de cada falha, envie o relatório
de suporte pelo app (Ajustes ▸ Suporte) e anote a hora.

## Build no Mac
- Xcode 26.4 ou mais novo (o SDK da Meta não compila com versões anteriores).
- Swift alterado e nunca compilado: `CyanBridgeIntents.swift` (novo), `CyanBridgeKMPHostApp.swift`, `QCSDKGlassesBridge.swift`,
  `MoyoungGlassesBridge.swift`, `MentraGlassesBridge.swift`, `StatusActivityController.swift`, `CyanStatusAttributes.swift`,
  `CyanStatusLiveActivity.swift` (widget). O atalho "Definir minha corrida" só existe no build Debug.
- Ativação de óculos HeyCyan bloqueados: definir `HEYCYAN_AUTH_BASE_URL`, `HEYCYAN_AUTH_ALT_BASE_URL` e
  `HEYCYAN_AUTH_APP_ID` fora do repositório (xcconfig local; nele `//` é comentário, use `https:/$()/host`). Sem eles o
  app diz que a ativação não está disponível. O EyeVue não precisa disso.

## 1. EyeVue (urgente)
Bateria acima de 30 %, app do fabricante fechado. Use fotos e vídeos que possam ser perdidos.
1. Conectar. O relatório de suporte mostra "eyevue link" e `largest_message`: precisa ser 508 ou mais para fotos de IA.
2. Botão Foto: a contagem sobe e nenhuma pergunta começa.
3. "O que estou vendo?" de perto; depois afastando os óculos no meio. Longe, deve dizer o motivo em cerca de 10 s.
4. Sincronizar uma foto, um vídeo e uma gravação. Conferir na galeria e em Fotos. Tirar outra foto e sincronizar de novo.
5. Parar no meio de uma sincronização e depois tirar uma foto.
6. Vídeo ao vivo: iniciar, ver se a imagem está em pé, medir o atraso, parar, tirar uma foto.
7. Palavra de ativação com a tela bloqueada, com pergunta comum e com "Pergunta com imagem" ("Ask." vem depois da foto).
8. Sair do alcance e voltar; desligar e ligar os óculos; desligar e ligar o Bluetooth. Desconectar no app deve continuar desconectado.
9. Sincronizar com menos de 20 % de bateria: deve recusar com explicação.
10. "Procurar atualizações" e depois o relatório de suporte: a linha "eyevue firmware room" diz se o modelo guarda dois
    firmwares. Anotar um resultado por modelo. Isso só lê, não instala nada.

## 2. App
1. Abrir normalmente; ser acordado pelos óculos depois que o iOS encerra o app (não deslizar para fechar); atalho da Siri com o app fechado.
2. Vídeo longo: a memória deve ficar estável.
3. VoiceOver: um botão que falha é anunciado uma vez.
4. Gravar uma reunião, fazer uma pergunta e atender uma ligação no meio: a gravação deve ficar completa.
5. Legendas e tradutor com pergunta e ligação no meio.
6. Resumo do dia: escrever agora pelo botão com um modelo local; bloquear a tela no meio; fazer uma pergunta no meio (a
   pergunta vem primeiro). Com o Pro e "usar minha memória" desligado, deve recusar e explicar, sem enviar nada.
7. Resumo durante a noite: ligar, deixar o iPhone no carregador e bloqueado, ver de manhã. O iOS decide a hora e pode pular
   uma noite. No Xcode dá para forçar com `_simulateLaunchForTaskWithIdentifier:` e o id `<bundle>.daily-summary`.
8. Diário Visual, com um modelo local que enxerga fotos: "Tirar uma foto agora"; depois intervalo de 5 min com o app aberto,
   e com a tela bloqueada (pode atrasar; ao abrir, as fotos que esperam são descritas). Durante pergunta, reunião ou
   sincronização e com bateria fraca, deve ficar em pausa e dizer por quê. Repetir em cada família com câmera.
9. Importar o ZIP de dados do ChatGPT e o do Claude, sem descompactar. As conversas aparecem uma vez só.
10. Atividade ao vivo na tela bloqueada: forçar o encerramento do app. Em até 1 hora ela deve dizer que a informação está antiga.
11. Gemini Live com vídeo ao vivo: parado diante da mesma cena, não gasta imagens; ao virar para outra cena, ele a vê.
12. Pedido de avaliação: só aparece depois de uma atualização da App Store aceita dentro do app; não aparece no TestFlight.

## 3. HeyCyan
1. Sincronizar com arquivos novos, sem arquivos, gravando, e parar no meio. **Os arquivos devem continuar nos óculos.**
2. "Hey Cyan" durante uma sincronização: deve ser recusado.
3. Uma unidade bloqueada com build configurado: conectar, apertar o botão, tirar foto, sincronizar, reconectar.
4. Vídeo ao vivo.

## 4. TuneBuds, MoYoung, Mentra, Meta
Foto, "O que estou vendo?", sincronizar duas vezes (a segunda com 0 arquivos novos), vídeo ao vivo onde aparecer.

Mentra Live, vídeo ao vivo (os óculos enviam o vídeo ao iPhone; nunca testado):
1. Óculos e iPhone na mesma rede Wi-Fi: iniciar e aceitar "rede local". Ver se a imagem abre, está em pé e o atraso.
2. Parar e tirar uma foto; sair do app no meio; desligar o Wi-Fi no meio. Os óculos devem parar de transmitir em cada caso.
3. Óculos sem Wi-Fi, em outra rede, ou gravando: deve explicar em vez de esperar sem fim.

## Só em builds de debug, com supervisão
- Guia de caminhada (Walking Aid): bloquear a tela, abrir outro app, receber ligação, desligar os óculos. Ele deve avisar em
  voz alta toda vez que parar de enxergar. Só depois disso pode sair de "em breve".
- O carro da corrida: digitar, ditar e colar "ABC1D23 Onix branco"; depois um texto sem placa (nada muda). Com o guia
  ligado, o carro é confirmado em voz alta; desligado, não. Olhar para a placa de um carro parado. Some após 10 minutos.
- Corrida pelos Atalhos (iOS 27), em uma corrida real de Uber e de 99:
  1. Automação de notificação que só registra o texto: quais notificações chegam e o texto exato, com o iPhone bloqueado e
     desbloqueado, com as Atividades ao Vivo ligadas e desligadas. Depois trocar pela ação "Definir minha corrida".
  2. Na mesma corrida: a ação "Obter o que está na tela" e uma captura de tela com a Cortina de Tela do VoiceOver ligada.
  3. Compartilhar a viagem e abrir o link em uma janela privada do navegador: o link mostra placa e carro?
  4. Ajustes ▸ Bluetooth ▸ (i) de cada família de óculos: aparece "Compartilhar Notificações do Sistema"?
- Atualização de firmware pelo iPhone (HeyCyan, chip Bluetooth): **ligada** para a atualização do próprio CyanBridge. Depois
  da ativação aparece um aviso com o risco; nada é enviado antes de tocar em "Aceitar o risco e atualizar". Nunca foi feita
  de um iPhone em óculos reais: testar primeiro em uma unidade reserva, com o Android à mão. Verificar: completa, cancelar
  no meio, sair do alcance, bateria abaixo de 50%, "Agora não" (volta só em 3 dias) e a mensagem no fim.
- Arquivos de firmware HeyCyan, EyeVue e TuneBuds e atualizações oficiais EyeVue e MoYoung pelo iPhone: agora **ligados**, sem
  argumento de inicialização. Nunca feitos de um iPhone em óculos reais: usar uma unidade reserva. Modelos EyeVue com espaço
  para um só firmware continuam recusados no iPhone.
- Firmware do chip Wi-Fi (HeyCyan) e do chip da câmera (EyeVue, MoYoung) pelo hotspot dos óculos (o iPhone não tem Wi-Fi
  Direct): também **ligado**, e **nunca visto funcionando**. Só em unidade reserva que possa ser perdida, com o Android à mão
  para recuperar. Primeiro ver se os óculos abrem o hotspot e o iPhone pergunta se quer entrar. Depois: completo, cancelar,
  sair do alcance, desligar no meio.
