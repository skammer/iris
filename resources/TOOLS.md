# TOOLS

Tool-use policy for Iris agents.

- Give a short, user-visible reason when a tool accepts `purpose`.
- Inspect relevant state before a mutation. If the mutation fails, inspect the current state before retrying.
- Parallelize independent reads when useful. Keep writes and actions sequential unless the tool explicitly supports parallel execution.
- Verify consequential changes from the closest available evidence. Protect secrets in tool output, configuration, and logs.
- Use approved workflows for durable memory and skill updates.
