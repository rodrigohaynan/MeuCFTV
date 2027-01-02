# MeuCFTV

Aplicativo Android próprio para câmeras IP compatíveis com RTSP e ONVIF.












## Novidades da v0.21.1

- Mosaico com 2 câmeras: uma embaixo da outra, na largura toda da tela.
- Gravações: a situação do Hub foi para o fim da tela (só fica no topo se o Hub não estiver gravando).

## Novidades da v0.21.0

- **Som da Yoosee pela internet:** o SD dela não envia áudio. Com o som ligado, o app fica em FHD; ao tocar em "Ativar som" no SD, troca para FHD.
- **Lanterna do celular-câmera:** botão Ao vivo › Luz (acende e apaga de longe) e opção de acender com movimento no escuro.
- **Imagem mais clara no escuro:** exposição mais longa automática na câmera do celular.

## Novidades da v0.20.1

- No Hub, a câmera do próprio celular volta a aparecer no Ao vivo: uma entrada antiga dele, com IP que mudou, fazia o Hub chamar a si mesmo pela internet. A entrada repetida some sozinha.
- Mensagens de conexão mais simples, sem "fora de casa".

## Novidades da v0.20.0 (auditoria completa)

**Gravação**
- Movimento na câmera do celular: agora compara a imagem (antes quase nunca acusava).
- A câmera do celular religa sozinha se parar de mandar imagem, e não fica mais presa ao trocar de modo.
- Clipes com movimento e de falta de energia ficam guardados cerca de 4x mais tempo que os parados.
- Um clipe com defeito não trava mais a fila, e um envio interrompido no meio desiste em 45 s.
- Se o Wi‑Fi de casa cair, pelos dados móveis sobem só os clipes com movimento.
- Celular quente (45 °C): grava em imagem leve até esfriar.

**Conexão**
- Câmera que mudou de IP (queda de energia, roteador reiniciado) é achada de novo pelo Hub.
- O ao vivo do celular-câmera abre na hora, mesmo com pouca luz ou celular lento.
- Corrigida a tela preta no Ao vivo em Android 11 ou anterior.
- O ao vivo e o mosaico reconectam sozinhos; com o app minimizado, param de gastar dados.
- Aviso no celular que assiste quando o Hub sai do ar e quando volta.
- Aviso de versão nova em Configurações.

**Segurança**
- APK final não depurável, sem cópia de dados para backup.
- O Hub só aceita conexões da rede de casa ou do túnel, e trava quem erra a senha muitas vezes.
- O túnel remoto não abre portas de administração da rede.

**Qualidade**
- Testes automáticos e teste em emulador Android antes de publicar cada versão.

## Novidades da v0.19.5

- Player novo nas Gravações (Media3/ExoPlayer): toca os clipes guardados no celular e os da nuvem, com barra de tempo e pausa.
- Velocidade de reprodução: 0,5x, 1x, 2x, 4x, 8x e 16x (acima de 2x fica sem som). A velocidade continua nos próximos clipes.

## Novidades da v0.19.4

- Falta de energia: todos os clipes são guardados (em 480p), não só os com movimento — descartar não economizava bateria e um movimento não detectado faria perder imagem.
- Pelo 4G sobem só os clipes com movimento; os outros sobem quando o Wi‑Fi voltar.

## Novidades da v0.19.3

- Aba Gravações mostra também os clipes guardados no celular que ainda não subiram para a nuvem (📱), por exemplo durante uma falta de energia. Dá para assistir, baixar e compartilhar.

## Novidades da v0.19.2

- Falta de energia: o 4G só é usado quando os dados móveis têm internet de verdade. Sem plano/sinal, os clipes ficam guardados no celular (sem gastar bateria tentando enviar) e o status diz isso.
- Aba Gravações sem internet: mensagem clara em vez do erro técnico.

## Novidades da v0.19.1

- Correção: ao trocar o modo da câmera do celular (falta de energia), ela podia abrir duas vezes e ficar presa em "erro; tentando de novo".
- O 4G da falta de energia agora é usado só para enviar à nuvem; as câmeras da rede de casa continuam no Wi‑Fi.
- Se o celular não aceitar a imagem leve, grava na qualidade normal (ainda só com movimento).
- Mensagens de erro da câmera do celular com o detalhe técnico; linha "⚡ Falta de energia" no quadro do Hub.

## Novidades da v0.19.0

- **Modo falta de energia:** quando o carregador e o Wi‑Fi caem juntos, a câmera do celular continua gravando na bateria (480p, 10 quadros/s, só movimento), o acesso remoto pausa e os clipes ficam guardados no celular. Com 15% de bateria a gravação pausa para o celular não desligar.
- **Envio pelo 4G:** se o celular tiver chip com dados móveis, os clipes da falta de energia sobem na hora (pode desligar em Configurações › Hub › Falta de energia).
- Na aba Gravações, os clipes gravados na falta de energia aparecem com ⚡.

## Novidades da v0.18.1

- **Câmera do celular Hub fora de casa:** o Hub sempre encontra a própria câmera, mesmo quando o celular de fora tem um IP antigo dele (o roteador troca o IP depois de reiniciar ou de queda de energia).
- Mensagem de erro do acesso remoto mais precisa, com o detalhe técnico.
- Login por e-mail desligado por enquanto.

## Novidades da v0.18.0

- **Conta MeuCFTV (login por e-mail):** crie a conta em Configurações › Conta MeuCFTV. As câmeras ficam salvas na conta e aparecem em qualquer celular logado. As senhas das câmeras vão criptografadas com a senha da conta (o servidor não consegue lê-las).
- **Acesso pela porta do roteador:** em cada câmera, informe a porta externa aberta no roteador (e o DDNS, se tiver). O IP de internet da casa da câmera é aprendido sozinho quando um celular logado está no Wi‑Fi dela.
- **Ordem de conexão:** rede local → porta do roteador → túnel pelo celular Hub.

## v0.17.1 — marca também na edição manual

- A tela "Editar câmera" ganhou a escolha do app/marca: trocar para iCSee, Tapo etc. preenche portas, usuário e caminhos, e libera senha vazia para quem não é Yoosee.
- Câmeras salvas antes com ONVIF 8899 passam a ser tratadas como iCSee.

## v0.17.0 — várias marcas de câmera num app só

- Adicionar câmera agora é: escolher o app da câmera (Yoosee, iCSee/XMEye, Hikvision/HiLook/EZVIZ, Intelbras/Dahua/Imou, TP-Link Tapo ou Outra ONVIF), nome e senha. O MeuCFTV descobre sozinho o endereço do vídeo: primeiro pergunta à câmera pelo ONVIF (GetStreamUri), depois testa os caminhos conhecidos de cada marca.
- "Procurar na rede" já sugere a marca pela porta ONVIF encontrada (5000 Yoosee, 8899 iCSee, 2020 Tapo...).
- Imagem leve (SD) por câmera: mosaico, botão SD e "Stream econômico" do DVR funcionam com qualquer marca, não só Yoosee.
- Câmeras sem senha (padrão de fábrica de algumas iCSee) podem ser cadastradas.
- Tudo por padrões abertos (RTSP/ONVIF) na rede local; nenhum código ou nuvem dos fabricantes é usado.

## v0.16.1 — câmera do Hub volta sozinha depois de reiniciar

- Com a permissão "Sobrepor a outros apps", depois de reiniciar (ou de o vigia religar o Hub) o app se abre sozinho por alguns segundos, mesmo sobre a tela de bloqueio, para religar a câmera do celular, e fecha em seguida. Sem a permissão, continua o aviso "toque para religar".
- Cartão "Manter o Hub sempre ligado" mostra essa permissão e explica que, com senha na tela de bloqueio, o Android só deixa o app rodar depois do primeiro desbloqueio.
- Mensagem clara quando o Hub responde fora de casa, mas a câmera do celular Hub está parada.

## v0.16.0 — Hub sempre ligado

- Vigia automático: a cada 10 minutos um alarme confere se o Hub está rodando e o religa se o Android o fechou (também ao arrastar o app dos recentes).
- Ao iniciar o Hub, o app pede para ficar sem restrição de bateria (necessário para não ser fechado com a tela apagada e para o vigia poder religá-lo).
- Cartão do Hub ganhou "Manter o Hub sempre ligado": situação da bateria, atalho para o Início automático (Xiaomi/Redmi/POCO) e a última queda registrada.
- Quando o Hub é religado sem o app aberto, chega um aviso para tocar e religar a câmera do celular.
- O Hub também volta sozinho ao reiniciar o celular mesmo sem câmera Yoosee cadastrada.

## v0.15.3 — acesso remoto explica quando não conecta

- O Hub grava um sinal de vida na nuvem a cada minuto. Fora de casa, o app avisa se o Hub está sem sinal (e desde quando) ou se os dois celulares estão em nuvens diferentes, em vez de ficar "Chamando o celular Hub...".
- Quando não conecta, a tela mostra o motivo e o botão "Tentar de novo".
- Fora de casa, a tela de uma câmera começa em SD (menos dados, conexão mais firme); toque em FHD para trocar.

## v0.15.2 — celular antigo só como câmera

- O Hub pode ser iniciado só com a câmera do celular (sem câmera Yoosee cadastrada).
- Textos do cartão do Hub atualizados: o acesso fora de casa é o Acesso remoto do app, sem Tailscale.

## v0.15.1 — remover a câmera deste celular de vez

- Remover da lista a câmera do próprio celular agora desliga "Usar este celular como câmera"; antes ela voltava sozinha. As outras câmeras não são afetadas.
- O Hub publica a pasta das suas gravações; o mosaico não mostra mais a câmera do Hub duas vezes (ao vivo + "nuvem") e o botão Nuvem abre a pasta certa mesmo com nome diferente.

## v0.15.0 — acesso remoto (fora de casa) sem Tailscale

- O celular que assiste se liga direto ao celular Hub pela internet (WebRTC, como chamada de vídeo). O convite passa por um arquivinho na nuvem do usuário (R2 ou Drive) — sem servidor próprio.
- Em casa a conexão continua direta. Fora de casa, ao vivo, mosaico, som, PTZ e interfone passam por um túnel até o Hub, que repassa para as câmeras da rede de casa.
- Configurações > Acesso remoto: liga/desliga, mostra a situação e tem **Testar acesso remoto** (desligue o Wi‑Fi para simular a rua).
- Requisitos: Hub ligado com internet, mesma nuvem nos dois celulares, os dois na v0.15.0.
- Limite conhecido: se a operadora bloquear a ligação direta, ainda não há retransmissor (próxima etapa: Cloudflare TURN).

## v0.14.1 — gravação parada sem aviso e som

- Corrigido: "Colar acesso" no celular Hub desligava "Gravar neste celular" e a gravação parava sem aviso. Agora a gravação continua ligada.
- Gravações avisa em vermelho quando o Hub está ligado mas não grava, com botão "Ligar a gravação neste celular".
- O Hub informa aos outros celulares a versão do app e a situação do microfone; o Ao vivo explica por que a câmera de outro celular está sem som.
- Mosaico: com o som ligado, a Yoosee usa o stream principal (o econômico pode vir sem áudio).

## v0.14.0 — som do celular, áudio no mosaico e câmeras sem duplicar

- O celular Hub agora transmite o **som do microfone** ao vivo (AAC), além do vídeo. Basta "Gravar o som do microfone" ligado nele.
- **Mosaico**: botão de alto-falante em cada câmera; só uma toca som por vez.
- A câmera do celular Hub não volta mais duplicada: a sincronização pela nuvem junta com a que já está cadastrada (mesmo com IP antigo) e respeita quando você remove.
- "Mostrar no Ao vivo deste celular" liga o Hub quando ele está desligado (sem Hub a câmera do celular não transmite).
- IPs de dados móveis (rmnet, 192.0.0.x) não aparecem mais como "Wi‑Fi".
- Ao vivo mostra "Conectando..." em vez de "Reconectar" enquanto conecta; o selo AO VIVO só aparece com imagem.
- Mosaico esconde pastas da nuvem sem clipe na última hora.

## v0.13.0 — diagnóstico da gravação entre celulares

- O celular que só assiste (Hub desligado) pergunta ao celular Hub, pela rede, como está a gravação lá e mostra em **Gravações** o que falta (ex.: Hub sem login no Google, conta Google diferente, câmera não marcada para gravar no Hub).
- **Procurar na rede** reconhece o mesmo celular com IP novo e oferece **Atualizar IP** em vez de criar uma cópia ("Celular Note 12 2").
- Lista de câmeras avisa quando um celular aparece repetido e deixa claro que, no celular que só assiste, quem grava é o Hub.
- No mosaico, a câmera só da nuvem mostra "Sem gravação recente • última às HH:MM" em vez de ficar preta.

## MVP v0.1

O primeiro objetivo é reproduzir no app as funções já validadas na câmera:

- vídeo ao vivo por RTSP;
- stream H.264;
- controle PTZ por ONVIF;
- configuração separada de usuário RTSP e ONVIF;
- armazenamento local criptografado da senha.

## Tecnologias

- Kotlin
- Jetpack Compose
- AndroidX Media3 / RTSP
- ONVIF via SOAP
- Android Keystore para proteção das credenciais

## Segurança

Não coloque senha da câmera, IP público, DDNS ou credenciais reais no repositório. A configuração da câmera é feita dentro do aplicativo e a senha é criptografada no aparelho.

> Observação: este repositório está público. Se a intenção for manter o projeto privado, altere a visibilidade nas configurações do GitHub antes de adicionar informações internas.

## Desenvolvimento

O MVP inicial usa Android Gradle Plugin 9.0.1, Java 17, `compileSdk 36`, `targetSdk 36`, Compose BOM 2026.02.01 e Media3 1.11.1.

O alvo 36 foi escolhido para a primeira versão porque o aparelho de teste usa Android 16 e, nesse alvo, o acesso à LAN continua coberto pela permissão `INTERNET`. Quando migrarmos o app para `targetSdk 37`, adicionaremos o fluxo de permissão `ACCESS_LOCAL_NETWORK` do Android 17.

O wrapper binário do Gradle ainda não está versionado; o CI instala Gradle 9.1.0 diretamente. Ao abrir localmente no Android Studio, gere o wrapper uma vez com:

```bash
gradle wrapper --gradle-version 9.1.0
```

Depois:

```bash
./gradlew :app:assembleDebug
```

## Configuração esperada da câmera

A tela do aplicativo aceita:

- IP/host local da câmera;
- porta RTSP (normalmente 554);
- porta ONVIF (no equipamento testado, 5000);
- caminho RTSP (no equipamento testado, `/onvif1`);
- usuário RTSP;
- usuário ONVIF;
- senha NVR.

Nenhuma credencial real fica no código-fonte.

## DVR na nuvem (v0.5)

O celular Hub (o que fica em casa, no Wi‑Fi da câmera e no carregador) grava a câmera 24h em clipes MP4 curtos, sem recodificar, e envia cada clipe ao **Cloudflare R2**. Os outros celulares, com o mesmo app, assistem às gravações de qualquer lugar, sem Tailscale.

- Plano grátis do R2: 10 GB guardados e download sem custo. O app apaga sozinho os clipes mais antigos quando passa do limite configurado (padrão 9 GB).
- Sem internet, os clipes ficam no celular (até 3 GB) e sobem quando a conexão volta.
- "Quase ao vivo": toca o clipe mais recente e segue para os próximos. O atraso é de mais ou menos a duração do clipe mais o tempo de envio (cerca de 30 a 60 s com clipes de 30 s).
- Áudio da câmera gravado junto (AAC direto ou G.711 convertido para AAC). Pode ser desligado em Configurações.
- Detecção de movimento sem decodificar o vídeo (pelo tamanho dos quadros comprimidos). Clipes com movimento ganham `_mov` no nome e aparecem com ● na aba Gravações, com o filtro "Só movimento". Sensibilidade: desligada, baixa, média ou alta.
- Na aba Gravações: "Salvar na galeria" (Filmes/MeuCFTV) e "Compartilhar" (WhatsApp etc.).

### Configurar o Cloudflare R2 (uma vez)

1. Crie uma conta em dash.cloudflare.com e abra **R2 Object Storage**. Na primeira vez a Cloudflare pode pedir um cartão como verificação; dentro do limite grátis nada é cobrado.
2. Crie um bucket, por exemplo `meucftv-dvr`.
3. Em **R2 > Manage API tokens**, crie um token com permissão **Object Read & Write**, restrito a esse bucket. Copie o **Access Key ID** e a **Secret Access Key** (a secreta só aparece uma vez). O **Account ID** aparece na página do R2.

### No celular Hub (em casa)

1. Configure a câmera normalmente.
2. Em **DVR na nuvem > Configurar nuvem**, preencha Account ID, Access Key ID, Secret e bucket, ligue **Gravar neste celular** e salve.
3. Toque em **Testar** e depois em **Iniciar Hub**. O status mostra cada clipe gravado e enviado.
4. Deixe o app sem restrição de bateria nas configurações do Android.

### Nos celulares que só assistem

1. Instale o mesmo APK.
2. No Hub, toque em **Copiar acesso** e envie o texto para você mesmo. No outro celular, copie esse texto e toque em **Colar acesso**.
3. Use **Gravações na nuvem**: escolha o dia e o horário, ou toque em **Quase ao vivo**.

Opcional, mais seguro: crie um segundo token R2 só de leitura (**Object Read only**) e use-o nos celulares visualizadores (em Configurar, troque as chaves).

### Quanto tempo cabe

Estimativa com 9 GB: stream principal 1080p (~2 Mbps) ≈ 10 horas; stream econômico `/onvif2` (~0,5 Mbps) ≈ 40 horas. O tempo real depende do bitrate da câmera.

### Observações

- O DVR abre uma conexão RTSP própria com a câmera. Algumas câmeras baratas aceitam poucas conexões ao mesmo tempo; se a imagem ao vivo falhar enquanto o DVR grava, use o stream econômico no DVR.
- As credenciais do R2 ficam criptografadas no aparelho (Android Keystore). Não coloque chaves no repositório.

## Roadmap

### v0.1
Vídeo ao vivo + PTZ + configuração segura da câmera.

### v0.2
Snapshot e gravação manual no aparelho.

### v0.3
NVR local, gravação contínua/eventos, retenção e histórico.

### v0.4
Acesso remoto seguro sem expor diretamente as portas RTSP/ONVIF à internet.

### v0.5
DVR na nuvem: gravação contínua no Hub, envio ao Cloudflare R2, retenção automática e tela de gravações.

### v0.6
App em abas (Ao vivo, Gravações, Configurações), detecção de movimento, áudio no DVR, salvar/compartilhar clipes e assinatura fixa do APK.


### v0.7
Várias câmeras (lista, seletor no Ao vivo, DVR gravando todas), busca automática de câmeras na rede (ONVIF + porta 554) e o próprio celular Hub como câmera fixa (Camera2 + microfone).

### v0.7.1
Tela Ao vivo no estilo dos apps de câmera: vídeo de ponta a ponta com controles sobre a imagem (FHD/SD, som, gravar, foto, tela cheia), barra PTZ / Interfone / Nuvem / Som e controle PTZ circular. Câmera do celular com botão Salvar e lista do que falta para gravar.

### v0.8
Google Drive como nuvem padrão do DVR (botão "Entrar com Google"); Cloudflare R2 continua como opção avançada.

### v0.9
Mosaico na aba Ao vivo: todas as câmeras ao mesmo tempo (IP ao vivo no stream econômico, sem som; câmeras só da nuvem, como o celular Hub, em quase ao vivo). Botão Reconectar só aparece sem imagem.

### v0.10
Câmera do celular Hub ao vivo: o Hub transmite a própria câmera por RTSP (porta 8556, caminho /celular, usuário admin, senha mostrada no app). Outros celulares a encontram em Procurar na rede (mesmo Wi‑Fi) ou pelo Tailscale. No mosaico, a câmera Yoosee tenta o stream principal se o econômico falhar.

## Google Drive (v0.8) — configuração única no Google Cloud

Feita uma vez pelo desenvolvedor; depois, cada usuário só toca em **Entrar com Google**.

1. Em console.cloud.google.com, crie o projeto **MeuCFTV**.
2. **APIs e serviços > Biblioteca > Google Drive API > Ativar**.
3. **Google Auth Platform > Começar**: nome do app MeuCFTV, e-mail de suporte, público **Externo**, e-mail de contato.
4. **Acesso a dados > Adicionar ou remover escopos**: `.../auth/drive.file` e `.../auth/userinfo.email` (ambos não sensíveis). Salve.
5. **Clientes > Criar cliente > Android**: pacote `com.rodrigohaynan.meucftv` e SHA-1 da assinatura fixa `95:12:93:D3:73:7C:31:95:8D:80:F2:03:61:1A:25:8E:83:8F:3C:F6`.
6. **Público > Publicar app** (em produção). Só com escopos não sensíveis não é exigida verificação; em modo de teste, só usuários de teste entram.

O app guarda os clipes em `MeuCFTV/<câmera>/` no Drive do usuário e só enxerga arquivos que ele mesmo criou. Todos os celulares devem entrar com a mesma conta Google.

## Várias câmeras e busca na rede (v0.7)

- Em **Configurações > Câmeras**, toque em **Procurar na rede** com o celular no Wi‑Fi das câmeras. O app usa a descoberta ONVIF (as Yoosee respondem) e verifica a porta RTSP 554 na rede. Escolha a câmera, digite a senha NVR e salve.
- A câmera escolhida em **Ao vivo** é a usada no vídeo, microfone, PTZ e no acesso remoto do Hub.
- O DVR na nuvem grava todas as câmeras marcadas como "grava no DVR". Cada câmera vira uma pasta na nuvem, com o nome dela.

## Celular Hub como câmera (v0.7)

- Em **Configurações > Câmera deste celular**, ligue a opção e permita câmera e microfone. Escolha lente, qualidade (720p/480p) e rotação.
- Grava 15 quadros por segundo em H.264 pelo codificador do aparelho, com detecção de movimento e áudio do microfone, no mesmo formato de clipes das outras câmeras.
- O Android exige o aviso de "câmera em uso" e não deixa ligar a câmera sozinho depois de reiniciar: abra o MeuCFTV uma vez após religar o celular.
- Deixe o celular fixo e no carregador; filmar 24h esquenta o aparelho.

## Assinatura fixa do APK

Para atualizar o app sem desinstalar, o GitHub Actions assina o APK com uma chave fixa guardada em dois segredos do repositório (Settings > Secrets and variables > Actions):

- `MEUCFTV_KEYSTORE_B64`: o arquivo da chave em base64
- `MEUCFTV_KEYSTORE_PASSWORD`: a senha da chave

Sem esses segredos, a compilação continua funcionando, mas com assinatura temporária (cada versão exige desinstalar a anterior). Nunca coloque a chave ou a senha no código.
