# Auditoría completa de LockSuite — errores encontrados y cómo se corrigieron (30/12/2026)

Punto de partida: BETA `0.7.36` (versionCode 199, commit `24bfa7d`). Se revisó la app del celular (227 archivos, 93.000 líneas), el servidor, el panel web, las reglas de la base de datos y la app de administración.

**Todavía no se probó en un celular real.** Sí se probó corriendo en Android de verdad, emulado en computadora: versiones 7, 9, 10, 11, 13 y 16 ([sección 15](#15-cómo-se-verificó)). Sale solo a **BETA (`0.7.37` / `200`)**. La versión estable (`0.7.36` / `199`, promovida el 31/12/2026) no se tocó, así que **los celulares con la estable siguen sin estos arreglos**. La lista de qué probar en un celular está en la [sección 14](#14-qué-probar-en-un-celular-de-verdad-en-este-orden).

## Índice

1. [Lo más importante, en corto](#1-lo-más-importante-en-corto)
2. [Tres avisos antes de actualizar](#2-tres-avisos-antes-de-actualizar)
3. [Internet y el filtro](#3-internet-y-el-filtro)
4. [Protecciones en pantalla (accesibilidad)](#4-protecciones-en-pantalla-accesibilidad)
5. [Instalación de apps y Tienda](#5-instalación-de-apps-y-tienda)
6. [PIN, período de gracia y rescate](#6-pin-período-de-gracia-y-rescate)
7. [Panel del celular, pantalla de inicio y activación](#7-panel-del-celular-pantalla-de-inicio-y-activación)
8. [Compras seguras y Verificación Google](#8-compras-seguras-y-verificación-google)
9. [Panel web y app de administración](#9-panel-web-y-app-de-administración)
10. [Servidor y base de datos](#10-servidor-y-base-de-datos)
11. [Maneras de evadir el filtro: cómo quedó cada una](#11-maneras-de-evadir-el-filtro-cómo-quedó-cada-una)
12. [Seguridad: qué se comprobó](#12-seguridad-qué-se-comprobó)
13. [Lo que NO quedó resuelto](#13-lo-que-no-quedó-resuelto)
14. [Qué probar en un celular de verdad, en este orden](#14-qué-probar-en-un-celular-de-verdad-en-este-orden)
15. [Cómo se verificó](#15-cómo-se-verificó)

---

## 1. Lo más importante, en corto

Estos son los errores que más daño hacían. El detalle de cada uno está más abajo, con el mismo número.

| N.º | Qué pasaba |
|---|---|
| 3.1 | En Android 7 y 8, al pasar de Wi-Fi a datos (o al revés) el filtro se apagaba unos 2 segundos y se cortaban las conexiones de todas las apps. |
| 3.2 | En los celulares sin IPv6 el filtro no levantaba nunca. |
| 3.4 | Algunos sitios no abrían nunca, sin ningún motivo a la vista. |
| 3.12 | «Bloquear Todo el Internet» no cortaba a todas las apps. |
| 3.17 | Si LockSuite fallaba dos veces en un minuto, el celular quedaba 5 minutos sin filtro ni protecciones. |
| 4.1 | Una protección de pantalla (WhatsApp, Mercado Pago, etc.) podía quedar apagada hasta reiniciar el celular. |
| 4.8 | Si otra app se colgaba, LockSuite se colgaba con ella y podía aparecer «LockSuite no responde». |
| 4.11 | Si LockSuite se reiniciaba con su pantalla de inicio adelante, podía colgarse y cerrarse varias veces seguidas. |
| 5.1 | Una app instalada mientras Android había cerrado LockSuite se quedaba para siempre. |
| 6.1 | Un PIN de 4 números se podía adivinar probando, en menos de una semana. |
| 6.3 y 6.6 | Si el celular se apagaba justo cuando empezaba o terminaba el período de gracia, quedaba abierto y no se cerraba más. |
| 6.4 | El rescate SOS dictado por teléfono no funcionaba nunca. |
| 8.7 | Cualquier falla en la ventana de Verificación Google cerraba LockSuite entero, con el filtro incluido. En Android 11 pasaba a veces con solo abrirla. |
| 9.1 | Quien controlara un celular podía ejecutar código en el panel web con la sesión del administrador. |
| 10.1 | Alguien haciéndose pasar por un celular podía lograr que la Tienda le ofreciera a toda la flota una app con otra firma. |
| 10.3 | El problema de un solo celular dejaba sin descargas de la Tienda a todos los demás. |

---

## 2. Tres avisos antes de actualizar

1. **Rescate SOS: usá el firmador nuevo.** Es el archivo `admin-backend/support/sos-signer.html`. Si tenés una copia guardada en una PC o un pendrive, reemplazala. Si alguna vez te toca usar la copia vieja, escribí el código con espacios en lugar de guiones.
2. **Wi-Fi de empresa o escuela que obligue a usar un proxy, en Android 7, 8 y 9:** esos celulares van a quedar sin internet en esa red. Es a propósito (ver 3.13). Queda anotado en el registro de errores del celular.
3. **El bloqueo por PIN equivocado ahora crece:** 5, 10, 20, 40 y 60 minutos. La primera vez sigue siendo de 5. Se borra con un PIN correcto o cambiando el PIN desde el panel.

---

## 3. Internet y el filtro

Archivos principales: `service/KosherVpnService.kt`, `util/NetworkForwarder.kt`, `util/DnsUpstreamExchange.kt`, `util/TunnelPacketResponder.kt`, `util/AdBlocker.kt`.

**3.1 — Cambiar de red apagaba el filtro (Android 7 y 8), o LockSuite no se enteraba (Android 9 o más).**
*Qué pasaba:* en Android 7 y 8, al pasar de Wi-Fi a datos LockSuite bajaba la VPN, esperaba 2 segundos y la volvía a subir. En ese rato no había filtro y todas las apps perdían la conexión que tenían abierta (llamadas, descargas, mensajes). Desde Android 9 no pasaba eso sino otra cosa: el aviso de «cambió la red» le llegaba hablando de su propia VPN, así que les seguía preguntando a los servidores de la red anterior hasta que fallaran, o hasta 5 minutos.
*Corrección:* la VPN ya no se baja, y LockSuite sigue las redes de verdad. Al cambiar, vuelve a averiguar en el momento a qué servidor mandar las consultas.

**3.2 — Celulares sin IPv6: el filtro no levantaba nunca.**
*Qué pasaba:* se pedía una dirección IPv6 y Android rechazaba la VPN entera.
*Corrección:* si falla, se reintenta con otras configuraciones, las últimas sin IPv6.

**3.3 — La VPN figuraba como «conexión con límite de datos», también en Wi-Fi.**
*Qué pasaba:* Google Play decía que esperaba Wi-Fi estando en Wi-Fi, y las copias de seguridad de WhatsApp y Fotos no se hacían.
*Corrección:* ahora vale lo que diga la red real.

**3.4 — Sitios que no abrían nunca.**
*Qué pasaba:* si la respuesta era muy grande llegaba cortada, y el sistema repetía la consulta por una vía (TCP) que el filtro descartaba en silencio.
*Corrección:* la respuesta se pide entera, o se achica conservando las direcciones; y las consultas por TCP se atienden, pasando por el mismo filtro.

**3.5 — Internet lento o «trabado» cuando el router contestaba tarde.**
*Qué pasaba:* se esperaba a un servidor, después al siguiente, hasta 8 segundos por consulta. Android espera 5 antes de darla por perdida.
*Corrección:* si el primero demora, se le pregunta también al segundo sin dejar de escuchar al primero, y gana el que conteste antes. Se recuerda por un rato cuáles no contestan. Si no hay red, se avisa en el momento.

**3.6 — Muchas consultas juntas se perdían.**
*Qué pasaba:* con la fila llena se tiraban las consultas nuevas y se seguían atendiendo viejas que ya nadie esperaba.
*Corrección:* más capacidad, y se descartan las viejas.

**3.7 — Las listas de bloqueo ocupaban unos 30 MB de memoria.**
*Qué pasaba:* en celulares con poca memoria eso ayuda a que Android cierre LockSuite.
*Corrección:* ocupan unos 2,5 MB (`util/DomainBlockList.kt`), con los mismos dominios bloqueados.

**3.8 — Al prender el celular, las primeras consultas pasaban sin revisar.**
*Qué pasaba:* la VPN arrancaba antes de terminar de cargar las listas.
*Corrección:* las primeras consultas esperan a que estén, con un máximo de 2,5 segundos.

**3.9 — Una VPN que había funcionado y después dejaba de recibir no se reparaba sola.**
*Qué pasaba:* con haber funcionado una vez, se la daba por sana para siempre.
*Corrección:* si pasan 6 minutos sin recibir nada con el celular en uso, se rehace sola. Como rehacerla corta las conexiones de todas las apps, no lo hace mientras algo esté usando internet (una llamada, una radio), y si se repite espera cada vez más.

**3.10 — Apps que decían «sin conexión» con internet andando, o que tardaban mucho en abrir.**
*Qué pasaba:* muchas apps averiguan si hay internet tocando un servidor de Google que el filtro captura, y nadie les contestaba. Las que probaban DNS cifrado esperaban el tiempo completo antes de rendirse.
*Corrección:* se les contesta la verdad sobre la red, y los intentos de DNS cifrado se rechazan al instante para que usen el camino normal, que es el filtrado.

**3.11 — Más servidores DNS públicos cubiertos.** Se amplió la lista de servidores ajenos que quedan obligados a pasar por el filtro.

**3.12 — «Bloquear Todo el Internet» no cortaba a todas las apps.**
*Qué pasaba:* solo ponía un proxy que no lleva a ningún lado. Las apps que no miran el proxy (mensajería, llamadas, juegos) seguían conectadas.
*Corrección:* la VPN tampoco les contesta ninguna dirección (`mdm/InternetCutPolicy.kt`). Quedan abiertas únicamente la vía por la que llega la orden de devolver internet, la hora del celular y las llamadas por Wi-Fi de la telefónica.

**3.13 — Un proxy escrito a mano en el Wi-Fi salteaba el filtro (Android 7, 8 y 9).**
*Corrección:* `util/NetworkProxyGuard.kt` lo anula mientras la red tenga uno. En Android 10 o más nuevo no hacía falta. En datos móviles no se toca el que ponen algunas telefónicas.

**3.14 — Reglas de sitios que figuraban puestas y no hacían nada.**
*Qué pasaba:* al pegar una dirección entera (`https://sitio.com/pagina`) la regla se guardaba así y no coincidía con nada.
*Corrección:* se limpia sola, o se rechaza explicando por qué (`dns/DomainRuleInput.kt`). Las que ya estaban mal guardadas se arreglan solas.

**3.15 — Dos órdenes a la vez se pisaban las reglas.** Si dos cambios de reglas llegaban juntos, uno se perdía. Ahora se aplican de a uno.

**3.16 — El interruptor de ofertas de Mercado Pago recién hacía efecto al reiniciar el celular.** Ahora es en el momento.

**3.17 — Dos fallas seguidas dejaban el celular 5 minutos sin filtro ni protecciones.**
*Qué pasaba:* si LockSuite fallaba dos veces en menos de un minuto, Android mostraba «LockSuite sigue fallando» y la dejaba congelada hasta que alguien tocara el cartel o pasaran 5 minutos. Después tampoco volvía a prender la VPN ni la accesibilidad. Es la explicación más probable de la accesibilidad que en algunos celulares quedaba «activada» pero muerta después de una falla.
*Corrección:* si LockSuite falla, se cierra sin cartel y Android la vuelve a levantar sola, con la VPN y la accesibilidad. Si otro servicio de LockSuite había quedado esperando turno detrás, la espera de Android podía subir a 44 s o casi 3 min; ahora, en las tres primeras muertes, una alarma de rescate la vuelve a levantar en **20 segundos como mucho**. A la cuarta falla seguida se le avisa a Android, como antes, para frenar una falla que no para.

**3.18 — En Android 9 se podía saltear el filtro prendiendo el DNS privado.**
*Qué pasaba:* LockSuite intentaba apagarlo, pero en esa versión Android no se lo permite por el camino normal. Y en todas las versiones, si alguien lo prendía, podía tardar hasta un minuto en apagarlo.
*Corrección:* en Android 9 lo apaga con el permiso que da el instalador, y en todas lo apaga en el momento en que alguien lo prende.

---

## 4. Protecciones en pantalla (accesibilidad)

Archivo principal: `service/LockSuiteAccessibilityService.kt`.

**4.1 — Una protección podía quedar apagada hasta reiniciar. El más grave de esta parte.**
*Qué pasaba:* al bloquear un navegador interno se borraban **todos** los avisos pendientes del servicio. Si en ese instante otra protección estaba actuando (WhatsApp, Mercado Pago, los ajustes de Accesibilidad, la pantalla de Wi-Fi público, la ficha de Google Play), quedaba marcada como «ocupada» y no volvía a actuar.
*Corrección:* solo se borran los avisos propios de esa tarea.

**4.2 — La guardia de la ficha de Google Play se apagaba si fallaba una sola revisión.** Ahora sigue aunque una revisión falle.

**4.3 — «A veces no rebota».**
*Qué pasaba:* cuando la pantalla cambia muchas veces seguidas se revisan solo algunas, y el último cambio podía quedar sin mirar.
*Corrección:* siempre hay una revisión de cierre.

**4.4 — Con un video o una cuenta regresiva en pantalla, no se revisaba nunca.**
*Qué pasaba:* se esperaba a que la pantalla se quedara quieta.
*Corrección:* hay una espera máxima (`util/CoalescedDelay.kt`).

**4.5 — Las apps tardaban de más en suspenderse o en volver cuando se apagaba o se prendía la accesibilidad.** Ahora se confirma en un segundo y medio en vez de esperar la vuelta siguiente. Con LockSuite suspendido no sigue mirando sin necesidad, para no gastar batería. Al prender el celular o al actualizar le da hasta 30 segundos a Android para conectarla, así en un celular lento no asoma la pantalla roja sin motivo.

**4.6 — La ventana de Wi-Fi público podía quedar abierta sin límite de tiempo** si fallaba algo al revisarla. Ahora la próxima revisión se agenda antes de mirar.

**4.7 — Si cambiaba la pantalla de inicio, LockSuite seguía recordando la vieja** hasta reiniciar. Ahora la vuelve a averiguar.

**4.8 — Una app colgada dejaba colgado también a LockSuite.**
*Qué pasaba:* para saber qué hay en pantalla, LockSuite le pregunta a la app que está adelante, y Android espera cada respuesta hasta 5 segundos. Si la app estaba trabada, las esperas se sumaban: el panel, la Tienda y la pantalla de inicio de LockSuite quedaban congelados, y podía aparecer el cartel «LockSuite no responde». Tocar «Cerrar app» en ese cartel deja el celular sin filtro.
*Corrección:* espera una sola vez (5 segundos como mucho), deja descansar a la app trabada y la vuelve a mirar apenas da señales de vida (`util/FrozenWindowGuard.kt`).

**4.9 — En Android 7, 8 y 9, la accesibilidad podía no volver después de actualizar LockSuite.**
*Qué pasaba:* es una falla del propio Android. Si la actualización cae justo cuando está conectando el servicio, lo da por conectado y no lo intenta más. Lo único que lo arregla es reiniciar el celular, pero la pantalla roja mandaba a apagarlo y prenderlo en Ajustes, que ahí no sirve.
*Corrección:* la pantalla roja lo explica y trae un botón para reiniciar (`util/ZombieHealPolicy.kt`).

**4.10 — La pantalla roja molestaba donde no debía.** Es la que tapa el celular cuando la accesibilidad está apagada.
*Qué pasaba:* se armaba de nuevo cada 5 segundos aunque ya estuviera a la vista. Parpadeaba y el texto volvía arriba, así que en una pantalla chica costaba llegar a los botones. Con el celular apoyado y la pantalla apagada, la volvía a encender cada vez: la batería no llegaba a la mañana. Y si entraba una llamada, quedaba encima del botón de atender.
*Corrección:* se queda quieta, no enciende la pantalla y espera a que la llamada deje de sonar. Sigue tapando todo lo demás, también las ventanas flotantes (`util/RedScreenPolicy.kt`).

**4.11 — LockSuite podía colgarse al volver a arrancar con una pantalla suya adelante.**
*Qué pasaba:* mientras ninguna ventana está lista, Android tarda 5 segundos en contestar qué hay en pantalla. Si la que faltaba era la de LockSuite (su pantalla de inicio, el panel o la pantalla roja), se quedaba esperándose a sí misma. Android la cerraba por colgada y volvía a empezar: en la prueba, tres veces seguidas.
*Corrección:* esa primera respuesta se espera aparte, y la pantalla no se frena.

---

## 5. Instalación de apps y Tienda

**5.1 — Una app instalada con LockSuite cerrado se quedaba para siempre.**
*Qué pasaba:* Android solo avisa de una instalación nueva mientras LockSuite está corriendo.
*Corrección:* al arrancar compara con la última lista de apps y revisa las nuevas con las reglas de siempre (`mdm/MissedInstallSweep.kt`). Ante la duda no toca nada.

**5.2 — Cancelar una instalación justo al empezar dejaba la Tienda «ocupada».** No se podía instalar nada más hasta reiniciar. Corregido en `util/StoreInstallCore.kt`.

**5.3 — La Tienda abría vacía con internet lento**, hasta medio minuto, y el botón de recargar no decía nada si fallaba. Ahora la lista aparece enseguida y lo que depende de la red va aparte, con aviso.

**5.4 — Pedir Amazon (y otras apps con mayúsculas en su nombre interno) no servía.** El pedido llegaba por una app que no existe: se aprobaba y nunca se habilitaba nada. Ahora se respetan las mayúsculas.

**5.5 — Una descarga ya arreglada en el servidor se descartaba igual** porque tenía la misma dirección que la que había fallado. Ahora se mira también si el archivo es otro.

**5.6 — La sesión de Google Play dependía del reloj del celular.** Con el reloj adelantado gastaba el cupo de descargas; con el reloj atrasado usaba una sesión vencida. Ahora cuenta el tiempo que falta.

**5.7 — Un ícono gigante podía cerrar la Tienda.** Ahora tiene un tamaño máximo.

**5.8 — Una instalación mandada desde el panel podía quedar en «instalando…» y trabar la siguiente.** Ahora, si falla, avisa y libera el turno.

---

## 6. PIN, período de gracia y rescate

**6.1 — Se podía adivinar el PIN probando.**
*Qué pasaba:* el bloqueo duraba siempre 5 minutos y después la cuenta empezaba de cero: 1.440 intentos por día. Con un teclado que escriba solo, un PIN de 4 números caía en menos de una semana.
*Corrección:* cada bloqueo seguido dura el doble, hasta una hora: unos 120 intentos por día. Con 4 números son unos tres meses en el peor caso; **con 6 números o más deja de ser posible en la práctica, y es lo que recomiendo usar.**

**6.2 — Cada pantalla contaba los intentos por su lado.** Con dos abiertas se podía seguir probando durante el bloqueo. Ahora todas usan el mismo control, y el intento se cuenta antes de verificarlo (`security/PinManager.kt`).

**6.3 — Si el celular se apagaba justo al terminar el período de gracia, quedaba abierto.**
*Qué pasaba:* el período se daba por cerrado antes de volver a poner los bloqueos.
*Corrección:* se da por cerrado después. Si se interrumpe, el próximo arranque lo termina.

**6.4 — El rescate SOS dictado por teléfono no andaba nunca.**
*Qué pasaba:* el celular muestra el código separado con guiones, y el firmador tomaba el guion como si fuera una letra.
*Corrección:* el firmador acepta guiones, espacios, todo junto, minúsculas y las confusiones típicas (O por 0, I o L por 1). Si falta o sobra una letra, lo dice.

**6.5 — En teléfonos con teclas, la tecla del medio no confirmaba el PIN y el botón Atrás no hacía nada.** Corregido.

**6.6 — Un perfil podía quedar puesto por la mitad.**
*Qué pasaba:* aplicar un perfil son unos 50 cambios, y en un celular lento tarda hasta 20 segundos. Si en ese rato el celular se apagaba o Android cerraba LockSuite, quedaba la mitad, y nadie se enteraba. Con el período de gracia era peor: quedaba abierto y sin vencimiento.
*Corrección:* al volver, LockSuite termina sola lo que faltaba (`mdm/UnfinishedProfile.kt`), y el vencimiento de la gracia se guarda antes de abrir el celular.

---

## 7. Panel del celular, pantalla de inicio y activación

**7.1 — El cartel de la VPN decía «ACTIVO» con el filtro caído.** Miraba si había cualquier conexión parecida. Ahora mira la de LockSuite.

**7.2 — Exportar un perfil grande podía cerrar la app**, exportar sobre un archivo más largo dejaba restos del viejo, e importar un archivo gigante agotaba la memoria y se llevaba el filtro. Ahora hay topes y no se dice «listo» si no se guardó (`util/SafFiles.kt`).

**7.3 — Cambios de la lista blanca que se perdían** al cambiar de pestaña, o que se pisaban entre sí. Ahora se guardan en orden y no dependen de la pantalla.

**7.4 — «Nueva App» reemplazaba sin avisar a una que ya existía, el selector mostraba solo 80 apps**, y no se avisaba al importar una lista vacía. Corregido, y el selector ahora tiene buscador.

**7.5 — La pantalla de inicio quedaba vacía** después de liberar apps suspendidas. Ahora se actualiza.

**7.6 — Los íconos ocupaban unos 60 MB de memoria.** Se cargan a un tamaño razonable.

**7.7 — La pestaña Aplicaciones podía quedar con la ruedita girando para siempre.** Corregido.

**7.8 — La activación por Root quedaba en «Activando…» sin poder cerrarla**, y se cortaba a los 25 segundos dejando cuentas en pausa. Ahora espera lo necesario, avisa si falla y reactiva las cuentas.

**7.9 — La activación inalámbrica no detectaba bien los puertos en celulares sin IPv6.** Corregido.

**7.10 — Un solo sitio con un nombre raro hacía que el panel dejara de ver al celular**, porque la base rechazaba el envío entero. Ahora esos nombres se limpian (`util/FirebaseKeys.kt`).

**7.11 — La barra de brillo solo aclaraba esa pantalla** y al salir volvía como antes. Ahora cambia el brillo de verdad y se puede dejar en automático.

**7.12 — Textos y detalles a la vista:** códigos internos que aparecían en la lista de respaldos y una instrucción vieja sobre la cuenta de Google. En la Tienda, buscar algo que no existe decía «Todavía no hay apps para mostrar», como si estuviera vacía: ahora dice que no hay ninguna app con ese nombre. En la pestaña DNS casi no se leían los botones de tiempo (1m, 15m, 30m, 1h), y tampoco los de estilo de la marca de agua. Corregido.

**7.13 — Órdenes del panel a varias apps se cortaban en la primera falla.** Las que venían después quedaban sin tocar. Ahora se aplican todas y el panel dice cuáles no se pudieron.

**7.14 — El «modo invisible» y las reglas de sitios contestaban siempre que sí**, aunque no se hubieran aplicado. Ahora contestan lo que pasó.

**7.15 — El panel se congelaba hasta 30 segundos al activar la pantalla de inicio de LockSuite**, porque esperaba a que Android terminara de poner el fondo de pantalla. También se congelaba al tocar «Bloquear apps populares no kosher», «Ocultar icono al suspender aplicaciones» y otros interruptores que después le mandan la lista de apps al panel web. Ahora ese trabajo va en segundo plano.

**7.16 — En Android 7, LockSuite se cerraba al activarse desde el propio celular.** Usaba una función que esa versión no tiene. Corregido.

**7.17 — En la pantalla de inicio, el ícono de Bluetooth prendido no aparecía nunca en Android 7 a 11.** Faltaba declarar un permiso. Corregido.

**7.18 — En Android 7, 8 y 9, sacar la pantalla de inicio de LockSuite hacía que Android la cerrara al rato.**
*Qué pasaba:* la próxima vez que cualquier otra app se ocultaba, se actualizaba o se cerraba, Android cerraba también a LockSuite, con el filtro incluido. Volvía sola en segundos, pero podía pasar justo mientras se aplicaba un perfil (6.6).
*Corrección:* se la apaga de otra manera, que no despierta esa falla de Android, y se cierra en el momento.

**7.19 — En Android 8.1 y 9, encender la pantalla de inicio de LockSuite trababa la de fábrica; y hasta Android 10, apagarla dejaba la pantalla en negro.**
*Qué pasaba:* al encenderla, cambiar a la vez la pantalla de inicio y su fondo hacía que en Android 8.1/9 el launcher de fábrica se trabara hasta que se apagaba el de LockSuite. Y hasta Android 10, cerrar una pantalla de inicio que está adelante escondía la que queda debajo y dejaba todo negro.
*Corrección:* en Android 8.1 y 9 se cambia solo el fondo de la pantalla de bloqueo (el de inicio igual lo pinta LockSuite), y hasta Android 10 primero se abre la pantalla de fábrica y recién después se cierra la de LockSuite cuando ya quedó tapada.

**7.20 — Modo kiosco y pantalla de inicio tras actualizar LockSuite.**
*Qué pasaba:* al encender el kiosco con la pantalla de LockSuite ya abierta no se anclaba en el momento; al apagarlo o suspender LockSuite podía cerrarse o dejar anclada la pantalla; y al actualizar LockSuite con su pantalla de inicio adelante, se perdía la pantalla (quedaba la de fábrica o vacía) y en varias versiones se soltaba el kiosco.
*Corrección:* el kiosco se ancla en el momento, se suelta antes de vaciar la lista de apps o cerrar la pantalla, y tras `MY_PACKAGE_REPLACED` LockSuite reafirma el componente/HOME/kiosco y vuelve a abrir su pantalla de inicio (solo si estaba adelante o si el kiosco perdió el anclaje).

---

## 8. Compras seguras y Verificación Google

**8.1 — Una imagen animada grande podía pasar sin que se revisaran todos sus cuadros.** Ahora se mira el archivo entero y las animadas se entregan quietas (`shopping/RasterSniffer.kt`).

**8.2 — Una foto o un video que el sitio declaraba como «otra cosa» pasaba sin revisar.** Ahora se reconocen por su contenido.

**8.3 — Productos de la propia tienda rechazados con «Enlace no permitido»** por tener ciertos caracteres en la dirección. Corregido.

**8.4 — Sin memoria, la tienda se abría y cerraba sin parar.** Después de dos veces seguidas avisa y deja un botón para reintentar. También se explica cuando la página no abre por un problema de certificado, y una ventana auxiliar ya no puede cerrar la tienda entera.

**8.5 — Abrir Verificación Google mientras Android actualizaba un componente cerraba LockSuite entero, con el filtro incluido.** Ahora avisa y vuelve al menú.

**8.6 — Un historial largo en Verificación Google también podía cerrar la app.** Ahora tiene un tope.

**8.7 — Verificación Google podía llevarse puesto al filtro.**
*Qué pasaba:* esa ventana usa el motor de Chrome, y corría dentro del mismo proceso que la VPN y las protecciones. Si el motor se caía, se cerraba todo. En Android 11 pasaba a veces con solo abrirla, por un error del propio Android que aparece cuando LockSuite recién arrancó.
*Corrección:* ahora corre aparte, como ya lo hacían las Compras seguras (`util/AppProcess.kt`). Si falla, se cierra esa ventana y nada más.

**8.8 — Al salir de una tienda podía aparecer «LockSuite no responde».** La pantalla esperaba a que la sesión terminara de guardarse. Ahora se guarda aparte, y en Verificación Google también (`util/WebCookies.kt`).

---

## 9. Panel web y app de administración

**9.1 — SEGURIDAD: un celular podía ejecutar código en el panel** con la sesión del administrador, porque un dato que escribe el celular se dibujaba sin limpiar. Ahora se aceptan solo los valores que existen y se muestran como texto.

**9.2 — La lista «Actualizar apps» estaba siempre vacía**, y además cortaba el resto de la ficha (DNS, Tienda, Pedidos, Acciones y Diagnóstico). Corregido; ahora una sección que falla no frena a las demás.

**9.3 — Un PIN equivocado quedaba recordado** y cada botón siguiente gastaba otro intento, hasta bloquearte. Ahora se olvida, se vuelve a pedir y se dice cuántos intentos quedan.

**9.4 — El carrito pedía el PIN una vez por cada cambio.** Ahora lo pide una sola vez y conserva lo que no se mandó.

**9.5 — «Olvidar PIN» no olvidaba el de la pestaña abierta**, y al cambiar el PIN quedaba recordado el viejo. Corregido.

**9.6 — Botones trabados y mensajes con códigos internos** cuando la respuesta llegaba rota o la sesión estaba cerrada. Ahora se explica en palabras. También se avisa enseguida que la lista de apps permitidas no se puede mandar vacía, y con qué botón se vacía.

**9.7 — Archivar o eliminar un celular perdía o dejaba suelta su lista de apps**, y el borrado definitivo dejaba restos. Ahora va todo junto.

**9.8 — Una orden a un grupo no decía en cuáles falló.** Ahora nombra cada celular y el motivo.

**9.9 — La huella de seguridad del QR de alta se tomaba del primer celular de la lista, sin revisar.** Ahora se usa la de la mayoría y se verifica su formato.

**9.10 — App de administración:** salía un cartel de «bloqueado» por cada imagen. Ahora sale uno solo, cuando lo bloqueado es la página. Esta app no se actualiza sola: para tener el arreglo hay que bajarla de nuevo (`LockSuite_Admin.apk`) e instalarla encima.

**9.11 — El diagnóstico mostraba el detalle de una falla vieja** al lado de cualquier cierre, aunque no tuviera nada que ver. Ahora aparece solo si el cierre fue por esa falla.

**9.12 — El registro podía decir «LockSuite estuvo CAÍDO» sin que fuera cierto** (Android 11 o más). Contaba como cierres de LockSuite los de las ventanas que abren páginas, que se cierran solas al terminar. Ahora distingue cada uno.

---

## 10. Servidor y base de datos

**10.1 — SEGURIDAD: se podía lograr que la Tienda publicara una app con otra firma.**
*Qué pasaba:* cuando un celular avisaba «esta copia no se pudo bajar», el servidor la rehacía sin comprobar la firma, y no verificaba que el aviso fuera cierto.
*Corrección:* solo rehace una copia que existe de verdad, exige la misma firma y una versión igual o más nueva. Saltear esa comprobación queda solo para el administrador.

**10.2 — SEGURIDAD: los identificadores de todos los celulares se podían leer sin sesión.** Estaban en una parte pública de la base. Ahora es pública solo la lista de apps de la Tienda, que es lo que la app necesita.

**10.3 — Un solo celular con problemas dejaba a todos sin descargas**, entre 15 minutos y 6 horas. También pasaba con un corte de red del servidor. Ahora hace falta que les pase a dos celulares distintos en media hora.

**10.4 — La tarea programada de la Tienda borraba sus propios interruptores.** Ahora los conserva.

**10.5 — El tablero de límites de uso no contestaba un permiso que piden los navegadores** cuando el panel y el servidor están en direcciones distintas. Hoy los dos paneles usan la misma dirección, así que no se notaba; quedó igual que las demás funciones.

---

## 11. Maneras de evadir el filtro: cómo quedó cada una

| Manera | Estado |
|---|---|
| Cambiar de red para aprovechar el hueco | **Cerrada ahora** en Android 7 y 8 (3.1); en 9 o más no servía |
| Poner un proxy en el Wi-Fi | **Cerrada ahora** en Android 7–9 (3.13); en 10 o más no servía |
| Usar otro servidor DNS o DNS cifrado | Ya estaba cerrada; **ampliada** (3.10, 3.11) |
| Instalar una app mientras LockSuite no corre | **Cerrada ahora** (5.1) |
| Apagar el celular al empezar o al terminar la gracia | **Cerrada ahora** (6.3, 6.6) |
| Probar PIN hasta acertar | **Cerrada ahora** (6.1, 6.2) |
| Dejar algo moviéndose en pantalla para que no se revise | **Cerrada ahora** (4.3, 4.4) |
| Fotos o videos disfrazados en Compras seguras | **Cerrada ahora** (8.1, 8.2) |
| Hacerse pasar por un celular para colar una app | **Cerrada ahora** (10.1) |
| Aprovechar los primeros segundos después de prender | Ya estaba cubierta; **reforzada** (3.8) |
| Activar el DNS privado de Android | **Cerrada ahora** en Android 9 (3.18); en 10 o más ya estaba, si el interruptor «Bloquear DNS privado» está encendido |
| Instalar otra VPN | Ya estaba cerrada |
| Otro usuario, perfil, app duplicada o espacio privado | Ya estaba cerrada |
| Desinstalar LockSuite, forzar su cierre o borrar sus datos | Ya estaba cerrada |
| Apagar la accesibilidad | Ya estaba cubierta; **reforzada** (4.5). Con el permiso que da el instalador vuelve a prenderse sola en un segundo |
| Cambiar el idioma para que LockSuite no reconozca las pantallas | Ya estaba cubierta: las más importantes se reconocen por su nombre interno, no por el texto, y hay un interruptor que impide cambiar el idioma |
| «Modo mantenimiento» de Samsung | Ya estaba cerrada: [según Samsung](https://docs.samsungknox.com/admin/knox-platform-for-enterprise/kbas/kba-1200-maintenance-mode-unavailable/), no está disponible si no se pueden crear usuarios, y LockSuite lo impide |
| Cambiar la fecha y la hora | Ya estaba cerrada |
| Modo seguro, restablecer desde los ajustes, depuración USB | Ya estaba cerrada |
| Instalar desde archivos o fuentes desconocidas | Ya estaba cerrada |
| Traductores, cachés y páginas intermediarias | Ya estaba cerrada |
| Asistente de Google, Gemini, «Rodear para buscar» | Ya estaba cerrada |
| Usar como navegador la ventana de Wi-Fi público | Ya estaba cerrada; **corregida** una falla (4.6) |

«Ya estaba cerrada» quiere decir que revisé el código que la cierra y está bien, **siempre que ese interruptor esté encendido en el perfil del celular**.

---

## 12. Seguridad: qué se comprobó

- **PIN y contraseñas:** en el celular y en la nube no se guardan tal cual, solo un resumen que no se puede dar vuelta directamente. Ese resumen no lo puede leer nadie desde afuera, ni un administrador desde el panel. En el panel, el PIN que escribís queda solo en la memoria de esa pestaña mientras está abierta. Las pantallas de PIN del celular no se pueden capturar.
- **Llaves y credenciales:** revisé todos los archivos y el historial completo del repositorio (más de 350 commits). No hay publicada ninguna contraseña ni credencial de tus cuentas. La única clave a la vista es la de los perfiles exportados (punto 4 de la sección 13).
- **Órdenes del panel:** cada una va firmada para un celular concreto, vence y no se puede repetir.
- **Actualizaciones de LockSuite:** Android exige que tengan tu misma firma, y si el archivo descargado no es el que se publicó, se descarta.
- **Respaldo de Android:** está desactivado, así que nadie puede sacar los datos de LockSuite por ahí.
- **Reglas de la base:** 137 comprobaciones, incluidos los intentos de ataque, todas en verde.

Revisé también varias sospechas que resultaron **no ser errores** o ser decisiones tuyas, y no las toqué.

---

## 13. Lo que NO quedó resuelto

Son decisiones tuyas o límites que no se arreglan con código. Van de mayor a menor importancia.

1. **El repositorio de GitHub es público.** Cualquiera puede leer cómo funciona cada bloqueo, y hay correos y registros de un celular real en los documentos y en el historial. No hay contraseñas, pero **recomiendo hacerlo privado**. Antes hay que revisar que nada de la Tienda dependa de que sea público (B.2).
2. **La identidad de los celulares ante el servidor es débil.** Alguien con conocimientos técnicos podría presentarse como un celular. Esta auditoría le recortó lo que puede hacer con eso (10.1 a 10.3), pero el cierre de fondo es activar App Check de Firebase, y hay que hacerlo con cuidado para no dejar afuera a los celulares sin Google Play (B.3).
3. **Cualquier administrador puede mandar actualizaciones sin saber el PIN del celular.** Está así a propósito, para poder actualizar toda la flota. Si algún día sumás más administradores, conviene repensarlo (B.7).
4. **Los perfiles exportados llevan una firma que se puede imitar**, porque la clave está en el código (B.5).
5. **El Waze de la Tienda está firmado por un tercero y no por Google.** Es una decisión pendiente (B.66).
6. **El filtro trabaja con los nombres de los sitios.** El tráfico que no usa nombres queda fuera de su vista. Cerrarlo del todo implica cambiar el tipo de VPN, y eso hoy rompe Android Auto (B.4, B.87).
7. **Hay momentos de pocos segundos en que Android no deja que el filtro esté:** al prender el celular (en ese rato el arranque protegido frena internet en casi todas las apps) y mientras se actualiza LockSuite. Vuelve sola. Cerrarlo del todo pide el mismo cambio que el punto 6.
8. **Reinstalar el sistema desde una computadora con los botones del celular** no se puede impedir desde una app. En Samsung se puede con Knox, que es gratis: el código está preparado, pero falta sumar el componente de Samsung y sacar la licencia.

---

## 14. Qué probar en un celular de verdad, en este orden

1. **Internet normal:** abrir varias apps y sitios. Un sitio bloqueado tiene que seguir bloqueado.
2. **Cambio de red:** apagar y prender el Wi-Fi cinco veces mientras escuchás un audio o bajás algo. No se tiene que cortar internet más que lo que tarda la red.
3. **Reinicio:** al prender, esperar internet y probar enseguida un sitio bloqueado.
4. **Protecciones de WhatsApp y Mercado Pago:** entrar y salir varias veces de las secciones bloqueadas. Tiene que rebotar siempre, no «a veces».
5. **Tienda:** instalar una app, cancelar otra apenas empieza y después instalar una tercera.
6. **PIN:** cinco intentos malos tienen que bloquear 5 minutos. Pasado ese rato, otros cinco malos tienen que bloquear 10.
7. **Período de gracia:** ponerlo corto y reiniciar justo cuando vence. Al prender tiene que quedar cerrado.
8. **Rescate SOS:** generar un código, dictarlo con guiones y firmarlo con el firmador nuevo.
9. **«Bloquear Todo el Internet»:** encenderlo, ver que WhatsApp no conecta y devolver internet desde el panel.
10. **Panel web:** abrir la ficha de un celular y ver que aparezca la lista de «Actualizar apps».
11. **Si tenés un Android 7, 8 o 9:** poner un proxy cualquiera en el Wi-Fi y comprobar que hay internet y que sigue filtrado.
12. **Un día entero de uso normal**, mirando la batería.

Si algo sale mal, en el panel, ficha del celular → Diagnóstico → «Registro de errores», queda anotado lo que pasó.

---

## 15. Cómo se verificó

- Compilación completa de la app y de la app de administración, firmadas y optimizadas igual que las que se publican, en GitHub y sin publicar.
- 954 pruebas automáticas de la app (108 suites, 0 fallos). Antes eran 816, y dos fallaban por errores verdaderos (5.2 y 7.9).
- Las pruebas del servidor, las 5 del panel web en un navegador real y las 137 de las reglas de la base, estas últimas en el simulador oficial de Firebase (`TODAS VERDES (137)`). Ahí solo habían corrido 44, en septiembre; las otras 93, nunca.
- Para los arreglos de seguridad y del panel se comprobó que las pruebas nuevas **fallan** con el código anterior.
- Una revisión de Android (`lint`) en verde en GitHub, que busca funciones inexistentes en celulares viejos. Encontró 7.16.
- **LockSuite corriendo en Android de verdad, emulado en computadora**, en las versiones **7, 9, 10, 11, 13 y 16** (API 24, 28, 29, 30, 33 y 36). En cada una se instaló la versión que hoy tienen los celulares (`0.7.36`), se la activó y se actualizó encima. Después se la puso a prueba: cambios de red, sin red, ahorro de batería, reinicios con y sin clave, fallas, intentos de instalar, de desinstalarla y de abrir el panel desde afuera, modo kiosco, actualización encima del launcher kosher, letra grande, pantalla acostada y miles de toques al azar.

En la corrida completa final (run `53033816724`): `API 24/28/30/33/36 nueva red` en verde; `API 24/28/30/33/36 nueva pantallas` en verde; `API 30 nueva equipo` y `API 28/33 nueva dedos` en verde; `al actualizar no asoma la pantalla roja` en verde en las 6 APIs; y `después de actualizarse sigue en su pantalla de inicio` (con y sin kiosco) recuperado en todas las APIs donde el sistema no tenía la accesibilidad zombi de Android 7. En `API 36` hubo **0 cierres y 0 ANR**.

Las mismas pruebas con la versión publicada, en Android 11, para comparar:

| Qué se hizo | Versión publicada (0.7.36) | Versión nueva |
|---|---|---|
| Hacer fallar LockSuite dos veces seguidas | No volvió en los 90 segundos que se midió, sin VPN. La accesibilidad no volvió en 8 minutos | Vuelve sola a los 17 segundos, con VPN y accesibilidad |
| Instalar una app no permitida con LockSuite cerrado | Se queda | La saca al segundo de volver |
| «Bloquear Todo el Internet» | Una app que no mira el proxy abría páginas igual | No abre nada |
| Averiguar un sitio por la vía TCP | Espera 5 segundos y falla | Contesta en el momento, filtrado |
| Una app que prueba DNS cifrado | Espera 8 segundos | Rechazo inmediato, y sigue por el camino filtrado |
| Abrir algo sin ninguna red | Colgado 20 segundos | Avisa en el momento |
| Cortar a LockSuite en la mitad de un perfil | Queda por la mitad. Si era el de gracia, sin vencimiento | Lo termina sola al volver |
| Abrir Verificación Google cuando Android 11 dejó mal al proceso | Se cierra LockSuite entera, con el filtro | Se cierra esa ventana y nada más |
| Leer la pantalla roja | Se arma de nuevo cada 5 segundos | Queda quieta |
| Dejar el celular apoyado, con la pantalla roja y la pantalla apagada | La enciende a los 4 segundos | Queda apagada |
| Una llamada mientras está la pantalla roja | Queda encima, no se puede atender | Aparece la llamada |
| Memoria en reposo | 189 a 306 MB | 75 MB |

- El propio sistema de pruebas tenía errores, también corregidos: en el panel, la primera falla tapaba a las demás.
- **Lo que no se pudo hacer:** probar en un celular real, con WhatsApp, Mercado Pago, los cambios que hace cada marca y la batería de verdad.

La prueba en Android emulado queda para la próxima: GitHub → Actions → «Prueba en Android emulado». No usa contraseñas ni publica nada.

El detalle técnico para las próximas sesiones está en `LOCKSUITE_CONTEXTO_PARA_IA.md`, punto B.173.
