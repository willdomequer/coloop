# Example plugins

`hello-time/` — the smallest useful plugin: registers a `world_clock` tool and two hooks.

```bash
mkdir -p ~/.coloop/plugins && cp -r examples/plugins/hello-time ~/.coloop/plugins/
uv run coloop plugin list
uv run coloop run "现在东京和伦敦几点？"
```

A plugin is a directory with `plugin.py` that defines `setup(api)`; packaged plugins can instead expose an
entry point in the `coloop.plugins` group. See the README section “插件”.
