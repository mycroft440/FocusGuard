# Menu de energia protegido — compatibilidade entre fabricantes

Análise do funcionamento atual, avaliação por marca e plano de melhoria.
Arquivos analisados: `service/ProtectedPowerMenuController.kt`, `service/PowerMenuActionTarget.kt`,
`security/PowerMenuProtectionPolicy.kt`, `service/BlockingAccessibilityService.kt`,
`admin/DeviceOwnerManager.kt`, `res/xml/accessibility_service_config.xml`.

Legenda de confiança: **[código]** confirmado lendo o código; **[fonte]** fonte pública (lista no fim);
**[hipótese]** precisa ser confirmado num aparelho da marca.

---

## 1. Como funciona hoje

1. **Quando liga**: com bloqueio ativo ou Modo Foco (`isBlockingSessionActive || focusModeSessionActive`),
   o controlador pré-anexa uma janela `TYPE_ACCESSIBILITY_OVERLAY` opaca, invisível e sem toque. **[código]**
2. **Detecção** (`handleAccessibilityEvent`), em eventos de janela:
   - só aceita pacote `com.android.systemui` ou `com.samsung.android.systemui`; **[código]**
   - classe com `GlobalActions`, `GlobalActionsDialog(Lite)`, `PowerOptions`, `PowerMenu`, `SecGlobalActions` →
     reconhece na hora, sem ler texto; **[código]**
   - qualquer outra classe → precisa achar na árvore os textos de **Desligar e Reiniciar**, só em
     português, inglês e espanhol (`termsByAction`). **[código]**
3. **Proteção**: a janela fica visível, cobre a tela inteira e consome todos os toques. O usuário nunca toca
   no menu nativo, então não alcança o toque longo em Desligar/Reiniciar que pede o Modo de Segurança. **[código]**
4. **Encaminhamento**: ao tocar num cartão, o app procura o rótulo da ação no menu nativo (mesmos termos
   PT/EN/ES ou resource-id com `power_off`/`shutdown`/`restart`/`reboot`/`emergency`/`medical`), escolhe o
   controle (`PowerMenuActionTargetPolicy`) e alterna toque real (`dispatchGesture`, 40 ms) e
   `ACTION_CLICK`, até 4 vezes em Desligar/Reiniciar. Sucesso = o botão nativo sumir. **[código]**
5. **Reiniciar com Device Owner** usa `DevicePolicyManager.reboot()`, sem depender do menu. **[código]**
6. **Fechamento**: Cancelar → `GLOBAL_ACTION_BACK`; revisão a cada 350 ms; some quando a janela nativa some;
   limite de 30 s; com a tela apagada a proteção fica e a revisão pausa. **[código]**

O desenho é bom para menus no padrão AOSP e Samsung. Os problemas abaixo aparecem fora desse padrão.

---

## 2. Funciona em todas as marcas? Não.

| Marca / sistema | Como o menu é feito | Como se aciona | Modo de Segurança pelo menu | Situação provável hoje |
|---|---|---|---|---|
| Pixel e AOSP puro (Motorola, Nokia, Sony, Nothing, Asus, Lenovo, Fairphone) | SystemUI, `GlobalActionsDialogLite` | toque | toque longo em Desligar e em Reiniciar abre o diálogo "Reiniciar no modo de segurança" **[fonte]** | **Funciona em PT/EN/ES.** Em outros idiomas a proteção aparece, mas Desligar/Emergência não acham o botão nativo **[código]** |
| Samsung One UI | SystemUI com `com.samsung.android.globalactions` (`SamsungGlobalActions`) **[fonte]** | toque + toque de confirmação | toque longo na confirmação mostra "Modo de segurança" | **Funciona em PT/EN/ES.** One UI 9: abrir o menu bloqueia o aparelho e desligar/reiniciar pede PIN **[fonte]**; o reenvio de toque pode cair no teclado do PIN **[hipótese]** |
| Xiaomi, Redmi, POCO (MIUI 12+, HyperOS) | desenhado pelo plugin `miui.systemui.plugin` **[fonte]** | deslizar (HyperOS: arrastar para confirmar, só Desligar e Reiniciar) **[fonte]** | não documentado **[hipótese]** | Os eventos devem chegar com o pacote do plugin, que o filtro rejeita: **a proteção não aparece** e o menu nativo segue livre **[hipótese]**. Se aparecesse, toque/clique não acionaria o controle deslizante |
| OPPO, OnePlus, realme (ColorOS, OxygenOS) | `OplusGlobalActionsDialog` com `OplusShutdownView` desenhada à mão **[fonte]** | deslizar; um toque curto só fecha o menu **[fonte]** | não documentado **[hipótese]** | A classe casa com `GlobalActions`, então **a proteção aparece, mas Desligar/Reiniciar provavelmente não funcionam** (sem nós acessíveis ou fechando o menu) **[hipótese]** |
| vivo (Funtouch/OriginOS), Honor (MagicOS), Huawei (EMUI) | sem informação pública confiável | varia | não documentado | Depende da classe e do idioma: pode não aparecer ou aparecer sem encaminhar **[hipótese]** |
| Tecno, Infinix, itel (HiOS/XOS) | próximo do AOSP | toque | toque longo em Desligar → Modo de Segurança **[fonte]** | Como o AOSP, se a classe/pacote forem os padrão **[hipótese]** |
| Qualquer marca no Android 8.0/8.1 (minSdk = 26) | `GlobalActions` no `system_server`, pacote `android` | toque | toque longo | **Não é detectado**: o pacote `android` fica fora do filtro **[código]** |

**Limite que não depende de marca:** sem Device Owner, o Modo de Segurança também se ativa segurando
Volume − durante a inicialização. Nenhuma sobreposição bloqueia isso; só `DISALLOW_SAFE_BOOT` bloqueia. **[fonte]**

---

## 3. Problemas encontrados (do mais grave ao menos grave)

### P1 — Idioma: termos fixos só em PT/EN/ES **[código]**
O app vem em 20 idiomas, mas detecção e encaminhamento só reconhecem português, inglês e espanhol. Num
aparelho em alemão, francês, russo, japonês, hindi etc.:
- com classe `GlobalActions*` a proteção aparece, mas `findActionNode` não acha "Ausschalten", "Éteindre"…
  e o usuário vê "Esta ação não está disponível": **não consegue desligar pelo menu** (o Reiniciar só
  funciona com Device Owner);
- com classe genérica, o menu nem é reconhecido e fica exposto (Modo de Segurança acessível).

### P2 — Filtro de pacote estreito **[código]**
Só `com.android.systemui` (e `com.samsung.android.systemui`, que a Samsung parece não usar: o menu dela
fica dentro do `com.android.systemui`). Ficam de fora `miui.systemui.plugin` (Xiaomi) e `android`
(Android 8).

### P3 — Menus de deslizar (Xiaomi, ColorOS/OxygenOS/realme) **[fonte + hipótese]**
O encaminhamento só sabe tocar e clicar. Nesses menus o controle é arrastado, e na ColorOS um toque curto
fecha o menu. Proteção ativa nessas marcas = usuário preso sem conseguir desligar pelo menu.

### P4 — Com Device Owner a proteção é redundante, mas continua **[código]**
Com a proteção armada, o `DeviceOwnerManager` já aplica `DISALLOW_SAFE_BOOT`, e o próprio SystemUI deixa de
oferecer o Modo de Segurança no toque longo (`hasUserRestriction(DISALLOW_SAFE_BOOT)` no `onLongPress`)
**[fonte]**. Mesmo assim o controlador cobre o menu e depende do encaminhamento frágil, sem ganho.

### P5 — Não existe guarda para o próprio diálogo do Modo de Segurança **[código]**
Tudo depende de reconhecer o menu. Se o diálogo "Reiniciar no modo de segurança" aparecer (marca não
reconhecida, idioma, brecha do P7), nada o cobre. E quando o menu nativo some, a revisão confirma a ausência
e **esconde a proteção, deixando o diálogo à mostra**.

### P6 — Toque por coordenada sem conferir a janela do topo **[código + hipótese]**
`NativeTap` toca no centro do botão sem verificar se é a janela do menu que está no topo naquele ponto.
No One UI 9, depois do primeiro toque em Desligar, o aparelho pede o PIN; se a janela do menu continuar na
árvore, as tentativas 2 e 4 (toque real) podem cair nas teclas do PIN e contar como tentativas erradas.

### P7 — Brecha de toque durante o encaminhamento **[código]**
Durante cada toque real a proteção fica sem receber toques (~160 ms, até ~500 ms com a repetição). Um dedo
que encoste nesse intervalo vai ao menu nativo, e o gesto inteiro fica preso a ele (inclusive um toque
longo). Só é explorável quando o encaminhamento falha naquela marca, mas é uma porta para o Modo de Segurança.

### P8 — Detalhes menores **[código]**
- "Emergência" também casa com "Modo de emergência" do One UI antigo (ativa outro recurso).
- `findActionNodeInTree` (fallback) pega o primeiro nó que casa, sem a pontuação usada no caminho rápido.
- `service.windows` só enxerga a tela principal: o menu na tela externa do Galaxy Z Flip não é coberto.
- Após o toque, a proteção não sai da frente da tela de PIN/bloqueio de imediato (espera a próxima revisão).

### P9 — Riscos fora do menu (para registro)
- Android 17 com Proteção Avançada revoga serviços de acessibilidade que não são "ferramenta de
  acessibilidade" (`isAccessibilityTool="false"` aqui). **[fonte]**
- Modo de Segurança por tecla na inicialização (ver seção 2).

---

## 4. Plano

### Fase 0 — Diagnóstico por marca (sem mudar comportamento)
- [ ] Registrar no `FocusGuardLogger` uma assinatura do menu quando ele abre: pacote do evento e da raiz,
      classe, tipo/camada da janela, resource-ids encontrados, quais ações foram achadas e qual método
      funcionou (toque, clique, nenhum). Sem textos do usuário.
- [ ] Tela "Testar menu de energia" nas permissões: abre `GLOBAL_ACTION_POWER_DIALOG`, mostra se foi
      reconhecido e quais ações o app encontrou. Permite validar qualquer marca sem ADB.

### Fase 1 — Device Owner primeiro (P4)
- [ ] Se `UserManager.hasUserRestriction(DISALLOW_SAFE_BOOT)` estiver ativo, **não cobrir o menu**: o
      próprio Android já remove o Modo de Segurança e o menu nativo funciona em qualquer marca. Guardar o
      valor em cache e invalidar em `applyNuclearShield()`/manutenção.
- [ ] Manter `dpm.reboot()` no Reiniciar quando a proteção estiver em uso.

### Fase 2 — Termos no idioma do aparelho (P1)
- [ ] Criar um provedor de termos que lê as strings do sistema no idioma do aparelho via
      `Resources.getSystem().getIdentifier(nome, "string", "android")`: `global_action_power_off`,
      `global_action_restart`, `global_action_emergency`, `global_action_power_options`,
      `reboot_safemode_title`, `reboot_safemode_confirm` (conferir os nomes no AOSP de cada versão
      suportada; usar só os que existirem).
- [ ] Ler também as strings do SystemUI (`getResourcesForApplication("com.android.systemui")`), o que pede
      `<package android:name="com.android.systemui" />` em `<queries>`.
- [ ] Manter a lista fixa atual e ampliá-la para os 20 idiomas do app, mais os rótulos da Samsung, como
      reserva.
- [ ] Recalcular na troca de idioma (`onConfigurationChanged`). Manter a normalização atual.

### Fase 3 — Guarda universal do Modo de Segurança (P5, P7 e marcas desconhecidas)
- [ ] Reconhecer, em qualquer pacote (`android`, SystemUI, plugin), o diálogo de Modo de Segurança pelo
      texto da Fase 2 e, na Samsung, o botão "Modo de segurança" que surge dentro do menu.
- [ ] Ao reconhecer: mostrar na hora a janela já anexada (aviso "Modo de Segurança bloqueado"), acionar
      Cancelar do diálogo (`android:id/button2`) ou BACK e cobrir até ele sumir. Sem encaminhar nada.
- [ ] Esta camada roda mesmo quando o menu não foi reconhecido e é o que torna a proteção válida em
      qualquer marca.

### Fase 4 — Perfis por fabricante (P2, P3)
- [ ] Dois modos:
  - **COBRIR** (atual): AOSP/Pixel, Motorola, Samsung, Transsion e semelhantes: menu de toque e Modo de
    Segurança no toque longo.
  - **SÓ GUARDA**: menu nativo livre e apenas a Fase 3 ativa. Para Xiaomi/HyperOS, ColorOS/OxygenOS/realme
    e qualquer menu de deslizar.
- [ ] Decidir por `Build.MANUFACTURER` + pacote/classe vistos + resultado aprendido: se o encaminhamento
      falhar (`DONE_UNAVAILABLE` ou menu fechado sem ação) duas vezes no mesmo aparelho, gravar "só guarda"
      para aquele `Build.FINGERPRINT`.
- [ ] Incluir `miui.systemui.plugin` e `android` nos pacotes observados, mas só para o modo SÓ GUARDA e para
      a assinatura de diagnóstico, até a Fase 0 confirmar como esses menus se expõem.

### Fase 5 — Encaminhamento mais seguro (P6, P7, P8)
- [ ] Antes de cada toque real, conferir pelos `AccessibilityWindowInfo` (camada e área) que a janela do
      menu é a de cima naquele ponto, sem contar a proteção. Se não for, não tocar (só `ACTION_CLICK`).
- [ ] Se aparecer tela de bloqueio/PIN do SystemUI (classe com `Keyguard`/`Bouncer`, ou
      `KeyguardManager.isKeyguardLocked` com o menu fechado), encerrar a sequência e esconder a proteção na
      hora (One UI 9).
- [ ] Menu de deslizar em modo COBRIR, só se a Fase 0 mostrar que é necessário: arrastar com
      `dispatchGesture` (300–400 ms do botão ao fim do trilho) ou `ACTION_SET_PROGRESS` quando o nó for
      SeekBar. Preferir o modo SÓ GUARDA.
- [ ] Dar ao fallback `findActionNodeInTree` a mesma pontuação do caminho rápido; preferir rótulo exato
      ("Chamada de emergência") a parcial ("Modo de emergência").
- [ ] Z Flip / várias telas: usar `getWindowsOnAllDisplays()` (API 30+) e, se o menu estiver em outra tela,
      ficar no modo SÓ GUARDA.

### Fase 6 — Testes
- [ ] Testes de unidade no padrão atual (políticas sem Android): provedor de termos com recursos falsos,
      classificador do diálogo de Modo de Segurança, decisão de perfil, conferência da janela do topo.

---

## 5. Validação por marca (quando houver aparelho)
Para cada marca: abrir o menu pelo botão lateral, por Power + Volume + e pelo atalho do painel rápido;
conferir se a proteção aparece; testar Desligar, Reiniciar, Emergência e Cancelar; tentar toque longo;
repetir com o aparelho bloqueado, em PT, EN e um terceiro idioma, com e sem Device Owner.
Prioridade pela base no Brasil: Samsung, Motorola, Xiaomi/Redmi/POCO, realme/OPPO, Pixel.

---

## 6. Fontes
- Plugin da Xiaomi e menu de energia: <https://modules.kernelsu.org/en/modules/power11/>,
  <https://github.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation/issues/491>,
  <https://www.mundoxiaomi.com/hyperos/elegancia-boton-deslizante-hyperos-que-no-habia-reparado-ahora>,
  <https://www.xda-developers.com/xiaomi-redesigned-power-menu-volume-panel-miui-12-beta>
- ColorOS/OxygenOS: <https://github.com/Hdy08/NativePowerMenu>, <https://www.techbone.net/oppo/smartphone/turn-off>,
  <https://gadgets.beebom.com/guides/how-to-switch-off-oneplus-phones>
- Samsung: <https://xdaforums.com/t/mods-samsung-not-android-mods-collection-exynos.3772017/page-88>,
  <https://www.androidauthority.com/samsung-one-ui-9-power-menu-lockdown-mode-security-3673055/>,
  <https://9to5google.com/2026/06/01/one-ui-updates-lockdown-mode/>,
  <https://www.sammobile.com/news/one-ui-9-lockdown-mode-removed-power-menu/>
- AOSP (toque longo, `DISALLOW_SAFE_BOOT`, strings): <https://gitlab.e.foundation/e/os/android_frameworks_base/-/commit/bdb0e494b63f4e4e2974d5671a8c336dfa6357fc>,
  <https://gitlab.e.foundation/e/os/android_frameworks_base/-/commit/f95418e0cb1bfb26ea31eb0e7d664dfd6f457f03>
- Transsion: <https://www.technobezz.com/infinix-note-40-pro-keeps-restarting-how-to-fix>
- Android 17 e acessibilidade: <https://www.helpnetsecurity.com/2026/03/19/google-android-accessibility-api-restrictions/>,
  <https://android.gadgethacks.com/news/android-17-beta-2-blocks-popular-automation-apps/>
