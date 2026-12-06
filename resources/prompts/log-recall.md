{% if hits %}
FROM PAST RUNS' LOGS — what earlier runs actually did and saw, matched on {% if opening %}the task statement{% else %}your words{% endif %}; not memories, so nothing here was judged worth keeping. Open one to read the whole turn:
{% for h in hits %}- {{h.date}} {{h.tool}}: {% if h.withheld %}(text withheld: that branch had read content from outside the project, and opening the turn takes that on){% else %}{{h.snippet}}{% endif %}
  fetch_turn({"run": "{{h.run}}", "branch": "{{h.branch}}", "turn": {{h.turn}}})
{% endfor %}{% endif %}{% if source %}
    ↳ written from fetch_turn({"run": "{{run}}", "branch": "{{branch}}", "turn": {{turn}}}){% if to %} to turn {{to}}{% endif %}{% endif %}
