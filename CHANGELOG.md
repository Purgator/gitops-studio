# Changelog

## 0.4.1

### Git

- **Inline blame on lines you have not committed yet**: a line changed since the last commit, or any line of a new file, now reads `You, 5 minutes ago • Uncommitted changes` instead of nothing. The time is the last edit of that line in the editor; for a change made before the file was opened, it is the time the file was last written. Your format applies, with `{author}` as *You*, `{subject}` as *Uncommitted changes* and an empty `{hash}`.

## 0.4.0

### Start a repository from the IDE

- **A project that is not a git repository yet** no longer sends you to the setup wizard. The tool window offers **Create Git Repository** (`git init` in the project directory) and **Create and Publish…**.
- **Publish…** creates the repository on the hosting service, makes it the remote `origin` and pushes the current branch. Choose the account, where it goes (the project on Azure DevOps, the user or an organisation on GitHub and Gitea, the namespace on GitLab, the workspace on Bitbucket), its name, and whether it is private where the service has that notion. A repository without a commit is published as is: commit, then push.
- A git repository **without any remote** is offered the same **Publish…** instead of the message about cloud modules.

## 0.3.1

### Repository browser

- **Size of what you clone**: the *Clone* button and the summary line give the total size of the ticked repositories (`Clone 50 Repositories (1.2 GB)`), every folder shows the size of what it holds, and so does a selection of several rows. Sizes are the ones the service reports; repositories without one are counted apart.
- **Filters are check boxes**: *Show* **Cloned** / **Not cloned**, and *Only* **Behind the remote**, **Local changes**, **Not on the default branch**, **Checked**, **Failed**, which combine. The project list became a button that opens a list of check boxes, with *All* and *None*. The text filter stays next to them.
- **Check or uncheck several rows at once**: select rows (Shift or Ctrl + click, Ctrl+A), then press Space or click the box of one of them and they all follow. *Check Selected Rows* and *Uncheck Selected Rows* are also in the toolbar and in the context menu. Tick everything, select the fifty you do not want, untick them in one go.

## 0.3.0

### Repository browser

*Clone from Cloud* became **Browse and Clone Repositories…** (the clone button in the title bar of the tool window, the Git menu, Tools → GitOps Studio), a window that stays open while you work.

- **Every repository of the organisation** in one tree, grouped like the folders they are cloned into. What is already cloned shows its branch, the commits to push and pull and whether it has local changes; clones are recognised by their remote, wherever they sit in the directory and whatever address they were cloned from.
- **Tick and clone**: check boxes on repositories and on folders, *Check All Shown*, *Not Cloned*, *Behind the Remote*, *Invert*…, then *Clone n Repositories*. Several are cloned at a time, each row shows its progress and how it ended, and *Stop* interrupts.
- **Filters**: words that must all match the name or its project, `-word` to exclude, `*` as a wildcard; a project list; and *Not cloned*, *Cloned*, *Behind the remote*, *With local changes*, *Not on the default branch*, *Checked*, *Failed*.
- **Smart folders**: by project, by name prefix, both, or everything in one folder. Names that start with the same words, separated by `.`, `-` or `_`, share a folder (`Acme.Billing.Api` and `Acme.Billing.Web` go to `Acme.Billing`); the number of repositories that makes a folder and the number of levels are yours to set. The layout is computed over the whole organisation, so a repository lands in the same place whatever you clone with it.
- **Fetch**, **Pull** (fast-forward only) and **Checkout Default Branch** or a branch of your choice, on the ticked repositories, else the highlighted rows, else everything shown. A repository with local changes is never switched; one without the branch is skipped.
- *Open as Project*, *Open in Browser*, *Show in File Manager*, *Copy Clone URL*; double-click a clone to open it.
- Options: clone with SSH, prune when fetching, pull after checkout, 1 to 8 repositories at a time, and **Sign Git In with the Account** (Azure DevOps over HTTPS), which gives git the credential of the account so that it never asks for one. Off by default.

## 0.2.0

### Pull requests

- **Creation moved into the tool window.** The form is no longer a dialog: start a pull request, hide it, look at something else and come back to it as you left it with the **+** button.
- **Insert Commits** adds the subject of every commit of the branch to the description.
- **Generate** writes the description with a command of your choice (`claude -p`, `ollama run …`, anything that reads a prompt on its standard input). The prompt is a setting, and the result can be appended, replace the description, or rewrite the current one (useful with a template). JetBrains AI Assistant cannot be called by other plugins, hence the command.
- **Merge commit message**: the merge dialog shows the message and lets you edit it; a default template (`🔀 {title} (#{id})`, …) can be set in the settings and also applies to auto-complete.
- After a **push**, a notification offers to create the pull request when the branch has none.

### Pipelines

- The right-hand list shows the **stages** of the selected run with their jobs beneath, and the list of runs shows one mark per stage (Azure DevOps).
- **Rerun Stage** and **Rerun Failed Jobs of Stage** (Azure DevOps).
- New filter **Main branch**, next to *Current branch* and *All branches*.

### Interface

- The entries of the editor, project view and tab context menus are grouped in one **GitOps Studio** submenu.
- **Open In** submenu: a new entry named after the hosting service (for example *Azure DevOps*) opens the file on the server, with the organisation in the link.
- Fixed *Open on Azure DevOps* and *Copy Azure DevOps Link* for repositories cloned from the old `org.visualstudio.com` address: the links lacked the organisation.

### Git

- **Inline blame**: the line under the caret shows who last changed it, when and in which commit. *Show Commit of Current Line* opens that commit in the Git log; **Git → Inline Blame** turns the annotation on or off. The text is a format of your own: `{author}`, `{subject}`, `{hash}`, `{ago}`, `{date}` or `{date:dd/MM/yyyy HH:mm}`.
- The **status bar** shows the commits the current branch has to push and to pull (`↑2 ↓1`); click it to fetch.
- **Automatic fetch** at an interval of your choice. Off by default.
- **Gitmoji suggestions**: type `feature`, `fix`, `docs`, `refactor`… or the name of a gitmoji (`sparkles`) as the first word of a commit message and pick the gitmoji from the completion list. The picker also finds gitmojis by these words.
- Picking a gitmoji now leaves the caret right after it, ready to type the message.
- Fixed the gitmoji suggestions not popping up while typing the first word of the commit message.
- *Sync with Remote* no longer prunes remote branches unless you turn the option on.

## 0.1.0

First release.

### One workflow for every host

GitHub, Azure DevOps, GitLab, Bitbucket Cloud and Gitea / Forgejo, each as a module you can switch on or off. Modules that are off are never loaded.

### Pull requests

- **Create in seconds** (`Ctrl+Alt+Shift+P`): title and description filled from your commits or the repository template, default target branch, automatic push, reviewers, labels, linked work items, draft, auto-complete.
- **Review and complete**: reviewers and votes, checks and branch policies, conversation with replies, changed files in the IDE diff, approve / request changes, edit, publish a draft, merge with the strategy of your choice, abandon, reopen, check out the branch.
- The **status bar** shows the pull request of the current branch, or offers to create one.

### Pipelines

- Recent runs of the current branch or of every branch, their jobs, and job logs opened in an editor tab.
- Run a pipeline on a branch, rerun or cancel a run.

### Work items and issues

- Search, filter, create, change state, comment.
- *Start Working* creates a branch named after the item, from a template you choose.

### Git helpers

- Gitmoji picker in the commit message toolbar.
- Clean-up of local branches that are merged or whose remote branch is gone.
- One-click sync: fetch, prune and fast-forward the default branch without leaving yours.

### Setup and settings

- Guided setup that detects the host of your project and signs in with the vendor CLI (`gh`, `az`, `glab`), the git credential manager or a personal access token, verified before it is saved.
- One settings page per module, with its on/off switch, its accounts and its defaults.
- *Clone from Cloud*, *Open on …* and *Copy link* for any file and line selection.
