.PHONY: deploy pull server web nginx host invite
.NOTPARALLEL:

deploy: host server web nginx

pull:
	git pull --ff-only

server:
	sudo install -m 644 server/identity.py server/standby.py /opt/baby-monitor/venv/
	sudo systemctl restart baby-monitor

web:
	sudo install -d /var/www/baby-monitor
	sudo install -m 644 web/* /var/www/baby-monitor/

host:
	printf '%s\n' "$${HOST:?Set HOST=monitor.example.com}" | grep -Eqx '([a-z0-9-]+\.)+[a-z]{2,}'

nginx: host deploy/nginx.conf.template
	sed 's/monitor\.example\.com/$(HOST)/g' deploy/nginx.conf.template | sudo tee /etc/nginx/sites-available/baby-monitor >/dev/null
	sudo nginx -t
	sudo systemctl reload nginx

invite:
	sudo -u baby-monitor timeout 2 head -n1 /var/lib/baby-monitor/invitation
