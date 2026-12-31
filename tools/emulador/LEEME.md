# Prueba de LockSuite en un Android emulado

Corre en GitHub Actions (`.github/workflows/prueba-emulador.yml`) sobre Android 7, 9, 11, 13 y 16 de verdad,
emulados. Compila la app como se publica (release con R8), pero con **firma y Firebase de mentira**
(`preparar.sh`): el celular emulado no aparece en el panel ni escribe en la base, y no se usa ningún secreto.

Cada emulador empieza con la última BETA publicada (la etiqueta `v*-beta` anterior), la da de alta como dueña
del equipo, instala la nueva encima y recién ahí prueba. Con «vieja» corre lo mismo sin actualizar, para saber si
una falla es nueva o ya estaba.

| Archivo | Qué es |
|---|---|
| `compilar.sh`, `preparar.sh` | Compilan las dos versiones, con claves de mentira y el «control remoto». Solo corren en GitHub. |
| `gancho/` | El control remoto: un receptor que solo puede usar ADB, y algo que mantiene ADB prendido aunque un perfil lo apague. **No forma parte de la app publicada.** |
| `sonda/Sonda.java` | Consulta la red como cualquier app del celular. |
| `encender.sh`, `virtualizar.sh` | Crean y prenden el Android emulado. Con `solo`, nada más que eso. |
| `prueba.py` | Las comprobaciones, en partes: `red`, `pantallas`, `equipo`, `dedos` (toques al azar) y `gracia` (repite muchas veces la aplicación de ese perfil). |

Para correrla: GitHub → Actions → «Prueba en Android emulado» → Run workflow. En el registro de cada trabajo,
`ok` está bien, `MAL` hay que mirarlo y `dato` es solo información.

No reemplaza la prueba en un celular real: no hay WhatsApp, ni los cambios que hace cada marca, ni batería.
