package genki.cli

import genki.dsl.runAgent
import genki.sentinel.sentinel
import genki.tui.runTuiDemo
import go.os.exit

// Single `genki` binary (decision D23). Subcommands: docs/spec/01-architecture.md
const val USAGE = """usage: genki <command>

  sentinel serve [--addr host:port]   (default 127.0.0.1:9307)
                        run the Sentinel (data in GENKI_HOME, default /var/lib/genki)
  sentinel admin create --username x [--password-stdin]
                        create an admin user (prompts the password twice, no echo)
  sentinel vault rotate --new-key-file <path>
                        re-wrap all secrets under a new master key (stop the Sentinel first)
  login [url] [--username u] [--password-stdin]   (default http://127.0.0.1:9307)
                        obtain an API token, saved to ~/.config/genki/credentials
  agent upload <repo> <file> [--pin]
                        upload an agent binary to a repo (maintainer), --pin makes it the repo's agent
  agent builds <repo> | log <repo> <id>
                        the agent builds of a repo (status, tree hash, error) / the build log of one
  trigger add <repo> poll <glob> [--interval s] [--param k=v] | add <repo> cron "<expr>" | list <repo> | rm <repo> <id>
                        poll (git ls-remote) and cron triggers that start runs (maintainer to change)
  secret set <name> [--repo r] --value-stdin
                        store a secret (admin); the value comes from stdin, never from an argument
  secret bind <repo> <name> | unbind <repo> <name> | list
                        bind a secret to a repo (maintainer), remove the binding, list secret metadata (admin)
  data set <key> [--repo r] --value-stdin | get <key> [--repo r]
                        the data store: write (value from stdin) or read a plain-text value
  run <repo> [--ref r] [--param k=v] [--detach]
                        start a run and follow it (plain lines); exit 0 Succeeded, 1 any other end, 2 usage. ctrl+c leaves the run running
  repo add <name> <url> [--branch b] [--agent-source build|upload] [--credential-stdin | --credential-secret name] | repo list
                        add a repo (admin); the git credential is read from stdin, stored as the secret GIT_CREDENTIAL / the repo's; list the visible repos
  token create <repo> --label l [--expires-days n] | token list <repo> | token revoke <repo> <id>
                        repo tokens for scripts (maintainer): create prints the token once on stdout, the rest on stderr
  agent build <repo> [--ref r]
                        build the repo's agent now and follow the build (maintainer)
  tui [--url u]         connect to a Sentinel: repos, runs, start a run, live RunView, secrets, triggers, agent builds (needs a terminal)
  local [dir] [--only s] [--from s] [--param k=v] [--plain]
                        run a .genki pipeline locally (RunView, or plain lines)
  tui-demo              temporary (P0-S2): a counter on the terminal, j/k count, q quits
  demo-pipeline [flags] temporary (P1-02): sample pipeline through the agent contract (--describe, --param, --no-docker, ...)
"""

fun main(args: Array<String>) {
    val cmd = if (args.isEmpty()) "" else args[0]
    when (cmd) {
        "sentinel" -> sentinel(args.drop(1)) { }
        "tui-demo" -> runTuiDemo()
        "demo-pipeline" -> exit(runAgent(args.drop(1), demoPipeline()))
        "local" -> exit(local(args.drop(1)))
        "login" -> exit(login(args.drop(1)))
        "agent" -> exit(agentCommand(args.drop(1)))
        "trigger" -> exit(triggerCommand(args.drop(1)))
        "secret" -> exit(secretCommand(args.drop(1)))
        "data" -> exit(dataCommand(args.drop(1)))
        "run" -> exit(runCommand(args.drop(1)))
        "repo" -> exit(repoCommand(args.drop(1)))
        "token" -> exit(tokenCommand(args.drop(1)))
        "tui" -> exit(tuiCommand(args.drop(1)))
        else -> print(USAGE)
    }
}
