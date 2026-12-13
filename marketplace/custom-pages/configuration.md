## Project file .runners-bar

JSON with comments in the project root. Each runner becomes a Shell Script run configuration in its group. The file is reloaded on project open and on every change.

```jsonc
{
  "groups": [
    {
      "name": "Dev",
      "runners": [
        { "name": "Start", "command": "npm run dev" },
        { "name": "Tests", "command": "npm test", "terminal": false, "background": true },
        { "name": "API", "command": "php artisan serve", "cwd": "backend",
          "env": { "APP_ENV": "local" } },
        { "name": "Deploy", "command": "./deploy.sh production",
          "confirm": "Deploy to production?", "description": "Builds and uploads the shop" }
      ]
    }
  ]
}
```

| Key | Type | Default |
| --- | --- | --- |
| `groups[].name` | string | default group |
| `runners[].command` | string, required | – |
| `runners[].name` | string | the command |
| `runners[].cwd` | path relative to the project root | project root |
| `runners[].env` | object of strings | – |
| `runners[].terminal` | boolean: terminal or Run window | detected from the command (`ssh`, DB clients, `read`, `-it` → terminal) |
| `runners[].background` | boolean: start without opening the Run window or the terminal | the tab's own setting; new tabs get *Default for new tabs* |
| `runners[].confirm` | `true` (asks *Run 'Name' now?*), a question of your own, or `false` | the tab's own setting (*Ask Before Running*) |
| `runners[].description` | string, shown in the tab's tooltip | – |

The editor knows these keys (JSON schema): completion, a description on hover and a warning for unknown keys and wrong types.

The editor shows a run icon in the gutter next to each runner (at `name`, or at `command` without a name). Clicking it saves the file, syncs the bar and runs the runner.

Only the file in the project root is synced. A `.runners-bar` in a subfolder can be imported once: right-click it | *Import Scripts to Runners Bar...*, pick the runners and their group (`cwd` is relative to that file's folder).

The file is authoritative. Changing a runner updates its configuration, and removing a runner deletes it. Runners without a terminal run in the Run window, so Restart and Stop work.

Configurations are named `Name (Group)` (e.g. `Sandbox (Plugin)`), so equal names in several groups stay apart in the IDE's run configurations. Inside its group the tab shows just `Name`; this applies to every tab whose name ends in ` (Group)` of the group shown.

## Storage

| Scope | Location | VCS |
| --- | --- | --- |
| Personal tabs and groups, per-project overrides | `.idea/workspace.xml` | no |
| Shared groups | `.idea/runnersBar.xml` (+ `.idea/runConfigurations/` for configurations they need) | yes |
| Runners from the project file | `.runners-bar` | yes |
| IDE-wide defaults | `options/runnersBar.xml` | – |

Shared groups reload when the file changes, e.g. after `git pull`. To share a group or stop sharing it, use the group switcher or the checkbox in the settings.

## Settings

**Settings | Appearance & Behavior | Runners Bar**

**Appearance**: *All projects* sets the default. *This project* overrides it or is set to *Same as all projects*.

| Option | Values |
| --- | --- |
| Runners Bar | Shown / Hidden |
| Position | Top (below the toolbar) / Bottom (above the status bar) |
| Tabs | Left / Center / Right |
| Controls (bar menu, group switcher) | Left / Right |
| Menu arrow on tabs | Shown / Hidden (the tab menu is always available with a right click) |
| Menu button | Play arrow in a white pill / Play arrow, filled / Play arrow, outline / Plus (all projects only) |

**Groups in *project***: *Share with the team* per group. Shared groups are moved to `.idea/runnersBar.xml`.

**VS Code tasks / DDEV / Project scripts**: offer an import when a project opens. VS Code and DDEV are on by default, project scripts off.

**Finished runs**: when a run of at least *30* seconds ends while the IDE is in the background, a system notification plus a notification in the IDE with *Show Output* and *Run Again*. On by default; set the minimum duration or *Only failed runs*. Stopped runs are never reported.

**Run Anything (All Projects)**: prefix, default `bar`.

**Default for new tabs**: *Run in the background*, off by default. Tabs the bar creates from now on (new configuration, Run Anything, `.runners-bar`, imports) start without opening the Run window or the terminal; existing tabs keep their setting. A single tab is switched in its menu: *Run in Background* (the configuration's *Before launch: Activate tool window* option), or with `"background"` in `.runners-bar`. *Show Output* in the tab menu brings the run's tab to the front.

## Imports

- **`.vscode/tasks.json`** (root or a direct subfolder): `shell`, `process`, `npm`, `gulp`, `grunt`, `jake`, `docker-build`, `docker-compose`, plus `${workspaceFolder}`, `${env:…}` and the `osx`/`linux`/`windows` variants. Tasks that need `${file}`, `${input:…}` or only `dependsOn` are skipped. Imports run again idempotently.
- **DDEV** (`.ddev/config.yaml`): imports the standard `ddev` commands and `.ddev/commands/*/` into the group *DDEV*.
- **Project scripts** (root or a direct subfolder; right-click a file for any depth):

| File | Command | Group | Not preselected / skipped |
| --- | --- | --- | --- |
| `package.json` `scripts` | `npm`/`pnpm`/`yarn`/`bun run <name>` (by lockfile) | `npm` (etc.) | `pre…`/`post…` hooks, `install`, `prepare`, `postinstall`, … |
| `composer.json` `scripts` | `composer run-script <name>`, description from `scripts-descriptions` | `Composer` | `pre-…`/`post-…` events |
| `Makefile` | `make <target>`, description from `target: ## text` or `## text` above | `Make` | `.PHONY` and other special targets, `%` patterns, variables |
| `justfile` | `just <recipe>`, description from the comment above | `just` | `_private` / `[private]` recipes; recipes with required parameters greyed out |

In a subfolder the folder name is appended (`npm web`). Every import dialog lets you change the target group per section: an existing group or a new name.

## Run Anything

`bar <command>` creates a configuration, adds it to the bar and runs it. If a provider recognises the command (npm, Gradle, Maven, …), its configuration type is used. Otherwise the command becomes a Shell Script configuration.
