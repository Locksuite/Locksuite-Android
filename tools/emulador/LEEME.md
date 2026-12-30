# Prueba de LockSuite en un Android emulado

Corre en GitHub Actions (`.github/workflows/prueba-emulador.yml`) sobre Android 9, 11, 13 y 16 de verdad, emulados.
Compila la app como se publica (release con R8), pero con **firma y Firebase de mentira** (`preparar.sh`): el
celular emulado no aparece en el panel ni escribe en la base.

| Archivo | Qué es |
|---|---|
| `preparar.sh` | Claves de mentira y copia del «control remoto» a `app/src/release` (solo en la máquina de la prueba). |
| `gancho/` | El control remoto: un receptor que solo puede usar ADB. **No forma parte de la app publicada.** |
| `sonda/Sonda.java` | Consulta la red como cualquier app del celular. |
| `encender.sh` | Crea y prende el Android emulado. |
| `prueba.py` | Las comprobaciones: alta, VPN, DNS, cambio de red, corte total, accesibilidad, pantallas, reposo, reinicio. |

No reemplaza la prueba en un celular real: no hay WhatsApp, ni las modificaciones de cada marca, ni batería.
