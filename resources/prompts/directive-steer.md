**{% ifequal issuer "supervisor" %}The supervisor{% else %}{% ifequal issuer "watch" %}The harness's reflex{% else %}A human{% endifequal %}{% endifequal %} has intervened in this run.**

{{text}}

This takes precedence over anything the harness has told you. Act on it on this turn.{% if expect %} What it expects you to do next: `{{expect}}`.{% endif %}{% ifunequal issuer "supervisor" %}{% ifunequal issuer "watch" %} Open your reply with one sentence to them saying what you will do differently because of it, then make the call that does it.{% endifunequal %}{% endifunequal %}
