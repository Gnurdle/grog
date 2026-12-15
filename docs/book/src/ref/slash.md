# Slash commands

Typed at the CLI prompt. The authoritative table is `src/grog/core/slash.clj`;
this page is the user-facing summary.

| Command | What it does |
|---|---|
| `/help` | list available commands |
| `/project <name>` | switch the active project |
| `/clear` | clear the current turn context |
| `/model <name>` | switch the model for this session |
| `/approval` | list pending tool calls awaiting approval |
| `/approve <id>` | approve a pending call |
| `/reject <id>` | reject a pending call |
| `/jobs` | show the scheduled-job ledger |
| `/memory <query>` | search project memory |
| `/skills` | list skills available in this project |
| `/procedures` | list procedures in this project |
| `/quit` | exit |

## Notes

`/project` changes what every subsequent turn writes to. It is the command that
matters most for correctness, because memory is per-project and a turn run in the
wrong project lands in the wrong store.

`/approval` exists because tool calls can be held pending. A pending call is not
a failure — it is the spine waiting on a decision, and it will wait indefinitely.

Slash commands are a CLI affordance. The desktop UI does not have a text input,
so it has no slash commands; the spine's `POST /command` is the equivalent write
path for every client.