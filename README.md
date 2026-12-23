# STOX3 (app Android)

App Android do STOX3: abre a carteira de ações, FIIs e cripto dentro de um WebView.

- `app/src/main/assets/index.html`: a carteira (gerada por `build_android.py`, versão limpa, sem dados pessoais).
- `MainActivity.kt`: janela do app, anexar notas/arquivos, links externos no navegador.
- `Notify.kt` e `NotifBridge.kt`: avisos de abertura e fechamento do mercado (WorkManager) e a ponte da página para eles.
- `BioBridge.kt`: ponte para a digital ou o rosto do celular (janela de biometria do Android), usada para abrir o app além do PIN.
- `Bridges.kt`: ponte para buscar cotações (brapi, Binance, Mercado Bitcoin, Banco Central) sem as regras de CORS para salvar o backup em Downloads e para abrir a janela de compartilhar do Android.
- `.github/workflows/build.yml`: a cada envio para a branch `main`, o GitHub compila e publica o APK em **Releases** (marcador `ultima`).

Instalar no celular: abra a página de Releases do repositório, baixe `STOX3.apk` e instale
(o Android pede para permitir "instalar apps desconhecidos" para o navegador ou para o app Arquivos).

A chave `app/debug.keystore` é a antiga (pública). O APK sai com a chave própria do STOX3 (segredos `STOX3_KS` e `STOX3_KS_PASS`), com a passagem de uma para a outra.

## Google Play

- `StoreBridge.kt`: assinatura pela Google Play. Só é ligada no pacote da loja (`BuildConfig.PLAY`); no APK do link o app continua completo.
- `.github/workflows/loja.yml`: gera o pacote `.aab` da loja (Actions › Pacote da Google Play › Run workflow). Não publica nada.
- `docs/`: política de privacidade, termos e exclusão de dados (rascunho: falta preencher nome e e-mail de contato).
