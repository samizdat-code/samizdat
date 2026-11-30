{% if calls %}

CALLS IT RAN BEFORE THE LAST, IN ORDER (their output is in the result above)
{% for c in calls %}- {{c.tool_name}} {{c.args}} → {{c.category}}
{% endfor %}{% endif %}
