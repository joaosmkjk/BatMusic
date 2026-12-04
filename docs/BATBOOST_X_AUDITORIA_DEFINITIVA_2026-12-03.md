# BATBOOST X — Auditoria técnica inicial e plano de evolução

Data: 2026-12-03  
Base auditada: `main` em `c3314726c54f351bf51a836d8ea0778e81a32842`  
Branch de trabalho: `audit/batboost-x-definitive`  
Escopo: arquitetura Media3, gain staging, normalização LUFS/true peak, limiter, dinâmica, telemetria, testes e CI.

## 1. Estado e integridade do repositório

- A branch histórica `test/batloud-gain-budget-and-cache-v2` aponta para `f102f714`.
- A branch `main` está 68 commits à frente dessa referência histórica.
- A branch `feat/batloud-x-stereo-dynamics-validation` é uma linha de desenvolvimento anterior e não deve ser tratada como a versão atual.
- Esta auditoria parte de `main`; nenhuma implementação antiga será mesclada às cegas.
- GitHub Actions no commit auditado: workflow `Build APK`, execução 316, concluída com sucesso. O job executou `testDebugUnitTest assembleDebug` e publicou o artefato APK. Isso comprova o build/teste automatizado daquele commit, não validação auditiva em aparelho.

## 2. Arquitetura observada

### Pipeline

Em `app/src/main/java/com/batmusic/app/PlaybackService.kt`:

- Linhas 329–335: `DefaultRenderersFactory.buildAudioSink` cria `DefaultAudioSink` e registra `audioEngine.processor` via `setAudioProcessors`.
- Linhas 337–341: ExoPlayer recebe o RenderersFactory e os atributos de áudio de mídia.
- Linhas 365–385: PlaybackService publica a configuração de EQ, bass, BATGAIN, pré-ganho, compressor, multibanda e normalização.
- A aplicação do motor permanece dentro do BatMusic; não há alteração do volume global do Android neste caminho.

Caminho do sinal observado em `BatAudioProcessor.kt`:

1. PCM16 ou PCM float é decodificado para o buffer interno.
2. EQ, pré-ganho e compressor são processados quando o motor está ativo.
3. BATGAIN e makeup do compressor são aplicados no estágio de ganho.
4. Dinâmica multibanda é aplicada depois do processamento principal.
5. Ganho de normalização offline e compensação A/B são aplicados como post-gain.
6. O LookaheadTruePeakLimiter é o último estágio DSP antes da escrita do PCM de saída.

A ordem relativa a processadores internos e conversões internas do DefaultAudioSink não foi comprovada por inspeção do bytecode da dependência Media3. Não inferir essa ordem além do que o código do app declara.

## 3. Gargalo de ganho confirmado por inspeção e matemática

### Orçamento estático de 7 dB

Arquivo: `app/src/main/java/com/batmusic/app/audio/BatGainStaging.kt`

- Linhas 13–17: soma pré-ganho, resposta máxima estimada dos filtros, BATGAIN e makeup positivo do compressor.
- Linha 18: `headroom = max(0, stack - 7)`.
- Linha 19: `inputGainDb = preGainDb - headroom`.

Arquivo: `app/src/main/java/com/batmusic/app/audio/BatAudioProcessor.kt`

- Linhas 346–354: BATGAIN é convertido em ganho de 0 a aproximadamente +12,04 dB (100–300); o orçamento calculado reduz o ganho de entrada antes da multiplicação de BATGAIN e makeup.

Consequência matemática no caso simples (EQ, compressor e pré-ganho zerados):

| BATGAIN | Ganho solicitado | Atenuação de entrada | Ganho líquido antes do limiter |
|---|---:|---:|---:|
| 100 | 0 dB | 0 dB | 0 dB |
| 200 | +6,02 dB | 0 dB | +6,02 dB |
| 300 | +12,04 dB | cerca de −5,04 dB | cerca de +7 dB |

Portanto, de 200 para 300 o ganho líquido cresce apenas cerca de 0,98 dB, não cerca de 6 dB. O teste `BatGainStagingTest.kt`, linhas 102–106, codifica explicitamente esse orçamento: stack de 15,0206 dB resulta em headroom de 8,0206 dB e ganho de entrada de −6,0206 dB.

Isto é um gargalo confirmado do controle BATGAIN. Ainda não é prova de que simplesmente remover o orçamento melhoraria o áudio: isso pode aumentar a redução do limiter, a distorção e a fadiga auditiva. A correção precisa ser baseada em true peak medido por faixa e no ganho combinado dos demais estágios, não em elevar o teto do limiter.

## 4. Normalização entre faixas

Arquivo: `app/src/main/java/com/batmusic/app/audio/TrackLoudnessTools.kt`

- Linhas 67–81: alvo padrão de −16 LUFS, true peak máximo de −1,5 dBTP, ganho positivo limitado a +6 dB e corte limitado a −12 dB.
- O plano respeita a folga de true peak medida e recusa valores inválidos.

Arquivo: `PlaybackService.kt`

- Linhas 184–187: a transição de faixa reseta o medidor e inicia a análise/normalização da nova faixa.
- Linhas 394–431: o ganho é inicialmente zerado, a análise ocorre em coroutine e o novo ganho é aplicado quando termina.

Risco confirmado de experiência: numa faixa sem análise em cache, a reprodução pode começar sem o ganho normalizado e receber uma mudança de nível quando a análise terminar. Isso pode ser percebido como variação de volume dentro da mesma música. Próxima melhoria: aplicar ramp de ganho ao post-gain e avaliar pré-análise/cache de fila sem bloquear a thread de áudio.

A impressão digital da análise usa URI, tamanho e data de modificação. Para URIs em que o provedor não informa tamanho/data, o fingerprint pode ficar pouco discriminante; testar invalidação de cache em provedores diferentes.

## 5. Limitações de medição

### LUFS

Arquivo: `LoudnessAnalysis.kt`

O medidor implementa ponderação K, janelas momentâneas de 400 ms e gates absoluto/relativo. Entretanto:

- a acumulação integrada usa bins de 0,1 LU;
- não foi demonstrada conformidade integral com os vetores oficiais de teste ITU/EBU;
- o medidor de reprodução é usado para telemetria, não para alterar o ganho;
- a análise offline limita-se a mono/estéreo porque o layout de canais do decoder não é suficientemente confiável para atribuir pesos surround/LFE.

Não rotular a implementação como medidor normativo certificado até passar pelos vetores de conformidade.

### True peak

Arquivo: `AndroidTrackLoudnessAnalyzer.kt`

O analisador usa estimativa 4x/16 taps e o próprio código declara que é uma estimativa de engenharia, não uma afirmação de conformidade formal ITU-R BS.1770. O limiter também usa interpolação 4x/16 taps, lookahead e margem interna.

A versão ITU-R BS.1770-5 está em vigor. A medição usada para decidir ganho deve ser comparada com uma referência independente e vetores de teste antes de substituir o orçamento atual.

## 6. Dinâmica e telemetria

Arquivo: `MultibandDynamics.kt`

- O estágio de três bandas existe e não aloca no método `process`.
- O processador atual publica threshold e ratio, mas não publica redução de ganho por banda.
- O tempo de ataque/release usa valores internos padrão; a integração atual não oferece telemetria detalhada por banda.

Arquivos: `AudioEngine.kt`, `PlaybackService.kt`, `MainActivity.kt`, `BatMusicScreens.kt`

- Há telemetria de pico, RMS pré/pós, LUFS momentâneo/integrado e redução do compressor/limiter.
- `BatAudioProcessor` também calcula `normalizationRequestedGainDb`, `abMatchRequestedGainDb` e `postGainAppliedDb`, mas esses valores não são transportados pelo `AudioEngineMeter` nem publicados na sessão/UI.
- Falta expor ganho de entrada aplicado, headroom orçado e ganho de normalização efetivamente aplicado para explicar por que um controle não produz o ganho solicitado.

## 7. Alocação e desempenho

- Os buffers principais do `BatAudioProcessor` crescem quando necessário e são reutilizados depois; o caminho não deve ser declarado zero-allocation sem profiling.
- O analisador offline executa em Dispatchers.IO e decodifica em blocos; aloca buffers temporários por bloco, fora da thread de áudio.
- A visualização constrói arrays e executa análise espectral; medir separadamente e não confundir esse custo com o DSP de reprodução.
- Ainda faltam benchmarks reproduzíveis de CPU, alocação por bloco, underruns e estabilidade prolongada em hardware real.

## 8. Pesquisa técnica e critérios

Referências consultadas:

- ITU-R BS.1770-5 (em vigor): https://www.itu.int/rec/R-REC-BS.1770/en
- EBU R 128 v5.0: https://tech.ebu.ch/publications/r128/
- EBU Tech 3343, orientações de true peak: https://tech.ebu.ch/docs/tech/tech3343.pdf
- FFmpeg `loudnorm`: https://www.ffmpeg.org/ffmpeg-filters.html

A pesquisa confirma que normalização de loudness deve considerar loudness integrado e true peak; pico amostral não substitui true peak. A compressão dinâmica não deve ser introduzida apenas para elevar números: deve ser avaliada por loudness, LRA/crest factor, distorção e teste auditivo nivelado.

## 9. Plano de implementação

1. Construir testes de caracterização do orçamento atual e do ganho líquido por estágio.
2. Substituir o orçamento fixo de 7 dB por um orçamento consciente do true peak da faixa, do ganho de normalização e da resposta estimada dos filtros. Manter fallback conservador quando a análise não existir ou for inválida.
3. Suavizar alterações de normalização/post-gain entre blocos e faixas para evitar saltos de nível.
4. Publicar telemetria real de ganho solicitado/aplicado, headroom, normalização e redução de ganho multibanda.
5. Validar o detector de true peak contra referência independente e vetores ITU/EBU em 44,1/48/96 kHz, mono/estéreo, PCM16/float.
6. Rodar `testDebugUnitTest assembleDebug` em CI para cada mudança e manter artefato identificável.
7. Fazer A/B no mesmo aparelho, fone, arquivo e nível de referência. Não declarar melhoria auditiva sem medição e escuta controlada.

## 10. Estado desta auditoria

- [x] Repositório e branches inspecionados.
- [x] Arquitetura principal e caminho de ganho inspecionados.
- [x] Gargalo matemático do orçamento fixo identificado.
- [x] Normalização, limiter, medidor e telemetria inspecionados.
- [x] CI do commit-base verificado com sucesso.
- [ ] Mudanças DSP implementadas e testadas nesta branch.
- [ ] Referência true peak independente executada.
- [ ] Benchmarks antes/depois reproduzidos.
- [ ] A/B auditivo em aparelho real.
- [ ] APK final desta branch validado e entregue.

Nenhuma medição de melhoria de loudness percebido é reivindicada neste documento. A prioridade seguinte é implementar o orçamento de ganho por faixa com testes de fronteira, preservando a proteção do limiter.
