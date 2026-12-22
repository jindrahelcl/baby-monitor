.PHONY: install deploy pull server web nginx host invite enroll switch-monitor restore-monitor
.NOTPARALLEL:

state := /var/lib/baby-monitor
venv := /opt/baby-monitor/venv

install: host server web nginx
deploy: install

pull:
	git pull --ff-only

server:
	install -m 644 server/identity.py server/standby.py $(venv)/
	systemctl restart baby-monitor

web:
	install -d /var/www/baby-monitor
	install -m 644 web/* /var/www/baby-monitor/

host:
	printf '%s\n' "$${HOST:?Set HOST=monitor.example.com}" | grep -Eqx '([a-z0-9-]+\.)+[a-z]{2,}'

nginx: deploy/nginx.conf.template host
	sed 's/monitor\.example\.com/$(HOST)/g' $< > /etc/nginx/sites-available/baby-monitor
	nginx -t
	systemctl reload nginx

invite:
	timeout 2 head -n1 $(state)/invitation

enroll: host
	runuser -u baby-monitor -- $(venv)/bin/python -B $(venv)/identity.py "$(HOST)"

# Explicit one-time switch to a new app identity. Keep both sets of keys on rollback.
switch-monitor: host
	test -f $(state)/devices.sqlite3 && test ! -e $(state).previous
	systemctl stop baby-monitor
	mv -T $(state) $(state).previous
	systemctl start baby-monitor
	$(MAKE) enroll HOST="$(HOST)"

restore-monitor:
	test -f $(state).previous/devices.sqlite3 && test ! -e $(state).replaced
	systemctl stop baby-monitor
	mv -T $(state) $(state).replaced
	mv -T $(state).previous $(state)
	systemctl start baby-monitor
