.PHONY: install deploy pull server web nginx host invite
.NOTPARALLEL:

install: host server web nginx
deploy: install

pull:
	git pull --ff-only

server:
	install -m 644 server/identity.py server/standby.py /opt/baby-monitor/venv/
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
	timeout 2 head -n1 /var/lib/baby-monitor/invitation
