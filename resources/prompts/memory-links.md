[Memories linked to {{paths}} and the files they import — recall {id} for one in full:
{% for l in lines %}  {{l.id}} [{{l.kind}}]{% if l.changed %} (file changed since){% endif %} {{l.text}}
{% endfor %}{% if any-changed %}A memory marked "file changed since" was written before the latest commit to the file it names: the code has moved since, so check what it says against the file before relying on it.
{% endif %}]