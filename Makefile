.PHONY: android-update install update deploy pull server web nginx host invite enroll reset-pairing switch-monitor restore-monitor
.NOTPARALLEL:

state := /var/lib/baby-monitor
venv := /opt/baby-monitor/venv
site := /etc/nginx/sites-available/baby-monitor

install: host server web nginx
deploy: install

# Reuse the installed site on routine upgrades. A missing or ambiguous
# server_name must fail the host check before the service is restarted.
installed_host = $(shell awk '$$1 == "server_name" && NF == 2 { sub(/;$$/, "", $$2); print $$2 }' "$(site)")
update: export HOST ?= $(installed_host)
update: install
ifneq ($(strip $(APK)),)
update: android-update
endif

# Optional private distribution. Keep the APK outside the public web root.
android-update: export APK := $(APK)
android-update:
	@test -n "$$APK" || { echo "Set APK to a release APK or Android ZIP"; exit 1; }
	python3 -B deploy/stage-update.py "$$APK" "$(state)/update.apk"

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
	sed 's/monitor\.example\.com/$(HOST)/g' $< > $(site)
	nginx -t
	systemctl reload nginx

invite:
	timeout 2 head -n1 $(state)/invitation

enroll: host
	runuser -u baby-monitor -- $(venv)/bin/python -B $(venv)/identity.py "$(HOST)"

# Reinstalling the monitor invalidates both pairings. Use the checked-out
# helper even when the installed relay predates this command.
reset-pairing: export HOST ?= $(installed_host)
reset-pairing: host
	@set -e; systemctl stop baby-monitor; \
	trap 'systemctl start baby-monitor || exit 1' EXIT; \
	runuser -u baby-monitor -- $(venv)/bin/python -B - --reset-pairing "$$HOST" < server/identity.py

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
