PROBLEM:
{{problem}}

CURRENT WORK:
{{current|default:"(none yet)"}}

NOTES:
{{notes}}

CURRENT TASK LIST:
{{tasks|default:"(none)"}}

LATEST WORKER RESULT: {{latest}}

PROPOSED NEW STEPS:
{{proposals|default:"(none)"}}
{% if time-left %}
TIME LEFT: about {{time-left}} seconds, and the run is stopped when they are gone.
{% if not current %}Nothing exists yet, so NEXT is to write it, not to survey or probe: the worker looks things up as it writes.
{% endif %}{% endif %}{% if person %}
THE PERSON WHO ASKED FOR THIS HAS SAID, while the team worked. Each line holds until they say otherwise; plan and name the NEXT task within it:
{{person}}
{% endif %}{% if guidance %}
THE SUPERVISOR WATCHING THIS RUN SAYS:
{{guidance}}
{% endif %}
