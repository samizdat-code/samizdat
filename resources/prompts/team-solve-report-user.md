## The request
{{problem}}

## What each round's worker reported
{% for r in results %}- {{r}}
{% endfor %}
## Files changed
{% if files %}{% for f in files %}- {{f}}
{% endfor %}{% else %}(none recorded){% endif %}
## The change
{{diff|default:"(no diff available)"}}

## The check
{{check}}

## What the workers ran themselves
{% if worker.commands %}{% for c in worker.commands %}- {{c}}
{% endfor %}{% else %}(no shell commands)
{% endif %}{% if worker.evals > 0 %}- {{worker.evals}} REPL evaluation(s) that returned a value
{% endif %}
