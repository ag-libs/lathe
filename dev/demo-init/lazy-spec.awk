# Prints the lazy.nvim spec from the README's "Install the plugin" section: the first ```lua block
# after the **lazy.nvim** line. init0-setup.tape shows it, so the demo stays in step with the README.
/^\*\*lazy\.nvim\*\*/ { found = 1 }
found && /^```lua/ { inside = 1; next }
inside && /^```/ { exit }
inside { print }
