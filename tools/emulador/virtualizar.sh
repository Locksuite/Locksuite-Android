#!/usr/bin/env bash
# Deja que cualquier usuario de la máquina de GitHub use la virtualización: sin eso el emulador no prende.
set -euo pipefail
echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' | sudo tee /etc/udev/rules.d/99-kvm4all.rules > /dev/null
sudo udevadm control --reload-rules
sudo udevadm trigger --name-match=kvm
sleep 2
ls -l /dev/kvm
