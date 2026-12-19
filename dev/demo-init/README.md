# Neovim :LatheInit demo GIF

A short demo for Neovim users: add the lathe.nvim spec from the README, open a project that has no Lathe in its build, run `:LatheInit`, use it, and show with `git status` that the project is unchanged.
It is published as `docs/nvim-init-<hash>.gif`, in the README's Neovim section and the lathe.nvim mirror's setup section.
The main demo, which sets a project up through its build, is in [dev/demo](../demo/README.md).

## What it shows (≈40 s)

1. **Setup** (`init0-setup`): the lazy.nvim spec, which `lazy-spec.awk` takes from the README; a fresh petclinic clone reset to petclinic's own commit, so the registration `prepare.sh` committed is gone; the "isn't set up yet" toast; `:LatheInit maven` and its prompt; the build, its wait cut; go to definition.
2. **Use** (`init1-use`): completion in `Owner.java`, `grT` to `OwnerTests`, `:LatheSyncCaptureTest`, `<leader>tf` green, then `:qa!` and `git status`: *nothing to commit, working tree clean*.

`init1-use` runs on the clone `init0-setup` sets up, so render them in that order.

## Generate

Record with a released Lathe, so the `:LatheInit` prompt shows and downloads that version:

```bash
LATHE_VERSION=0.4.0 ./dev/demo/prepare.sh
LATHE_VERSION=0.4.0 ./dev/demo-init/record.sh
```

The prerequisites, the isolated Neovim config and the advice on recording well are the main demo's: see [dev/demo/README.md](../demo/README.md).
After the first render, re-time the `.ass` captions from the clips in `docs/videos/`, then run `LATHE_DEMO_RECAPTION=1 LATHE_VERSION=0.4.0 ./dev/demo-init/record.sh`.
