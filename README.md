# Cobblemon Aetheria — Navegação Alpha 0.1

Projeto-fonte de mod dedicado **somente ao servidor**, para Minecraft Java 1.21.1 / Fabric.

## O que faz
- `/aetheria setlobby` — operador define local seguro em `aetheria:lobby`.
- `/aetheria setrpg` — operador define início seguro em `minecraft:overworld`.
- `/lobby` — no RPG, salva posição do jogador e envia ao lobby.
- `/aventura` — no lobby, retorna à última posição salva; na ausência, usa ponto RPG definido.
- Salva posições em `world/aetheria_lobby_data`, substituindo arquivos corretamente (não falha por `File already exists`).

## O que NÃO faz ainda
- **Não envia automaticamente no login.** A integração com DirectAuth 1.3.2 precisa de evento/verificação de autenticação confirmada; um hook de conexão simples pode transportar o jogador antes de autenticar.
- Não cria portais físicos, não gerencia homes, não bloqueia comandos antes do login por conta própria (confia na proteção do DirectAuth; confirme em testes), não faz proteção de região.
- Não protege contra locais perigosos, caso o terreno tenha sido alterado depois de salvar um retorno.

## Compilar
Com GitHub: coloque todos os arquivos e pastas na raiz de um repositório e abra **Actions → Compilar Aetheria Lobby → Run workflow**. Ao concluir, baixe o artefato; escolha o `.jar` principal, não o `-sources.jar`. Pode-se usar `gradle build` em máquina com Gradle 8.10.2 e Java 21.

**Atenção:** o código foi preparado com base nas APIs documentadas, mas **não foi compilado nem testado neste ambiente** (sem dependências Minecraft/Gradle disponíveis). Podem ser necessários pequenos ajustes na compilação. Use servidor de testes antes de ativar no principal.

## Instalar após compilação
1. Faça backup de `world`, `config` e `mods`.
2. Remova `lobby-0.1.0.jar` (Fabric Lobby antigo) de `mods`.
3. Mantenha Multiworld desativado por enquanto.
4. Envie somente o `.jar` compilado à pasta `mods` do servidor. Já existe Fabric API.
5. Inicie. Confirme `Aetheria Lobby Alpha carregado` no console.
6. No lobby, em local seguro, execute `/aetheria setlobby` (com OP).
7. No mundo RPG, numa localização segura, execute `/aetheria setrpg`.
8. Teste `/lobby`, `/aventura`, sair/entrar e dados de Pokémon com conta de teste.

## Notas de segurança
O DirectAuth deve autenticar o jogador **antes** dos comandos. Não habilite o acesso público sem verificar que um usuário não autenticado não consegue usar `/lobby` e `/aventura`. A versão inicial é para ensaio manual de navegação, não um sistema completo de autenticação e entrada automática.
