# Perfil de inclinaciones por recorrido

Funcion local para ver como inclina la moto a cada velocidad. No usa cuentas,
servidores ni servicios externos.

## Requisitos

Para **grabar** un recorrido:

- `TIPO DE VEHICULO` en **MOTO**.
- WT9011DCL-BT50 **conectado y calibrado** con la moto vertical.
- GPS con permiso de ubicacion para tener velocidad y distancia.
- Monitor de seguridad: si esta parado, al pulsar `GRABAR RECORRIDO` se enciende
  tambien el monitor.

Para **ver** los recorridos ya guardados no hace falta el sensor ni el monitor:
basta con `TIPO DE VEHICULO` en MOTO.

El boton `PERFIL INCLINACIÓN DEL RECORRIDO` aparece debajo de `MODO`, en la
portada, en MODO MOTO aunque el sensor no este conectado, para poder ver el
historial. El menu de informacion (`Recorridos`) tambien abre la lista sin
sensor. Los archivos guardados siguen en `recorridos/` y verlos no depende del
sensor.

Grabar si exige el WT9011 conectado y calibrado: sin el, `GRABAR RECORRIDO`
queda desactivado y la tarjeta indica el motivo. Una grabacion en curso se puede
detener desde la pantalla de recorridos aunque se corte el enlace.

## Uso

1. Entra en `RECORRIDO`.
2. Pulsa `GRABAR RECORRIDO`. La grabacion es manual.
3. Al terminar, pulsa `DETENER RECORRIDO`.
4. Abre el recorrido en la lista para ver el resumen y la grafica temporal.
5. `COMPARTIR CSV` abre el selector de Android; el archivo no sale solo.

## Que se guarda

Un CSV por recorrido, con una fila cada 0,5 s:

```
t_ms,lean_deg,speed_kmh,pitch_deg
0,12.345,48.20,-4.100
500,-8.500,,3.250
```

- `t_ms`: tiempo desde el inicio.
- `lean_deg`: angulo Y del WT9011 (Pitch, inclinacion lateral) relativo a la
  calibracion, con el mismo signo que WitMotion: negativo = izquierda,
  positivo = derecha. La app no lo combina con el eje X ni recalcula la
  inclinacion con el acelerometro.
- `speed_kmh`: ultima velocidad GPS fresca; vacio si no hay dato.
- `pitch_deg`: cabeceo/culeo (eje Y de la pantalla) relativo a la calibracion;
  vacio en recorridos antiguos que no lo guardaban.

Junto al CSV se guarda un JSON con el resumen que alimenta la lista: duracion,
tiempo en movimiento, distancia, maximos izquierda/derecha, p90, tiempo por
encima de 20 y 30 grados, balance, velocidad media/maxima, huecos y la serie
temporal reducida (una muestra cada 5 s) para la grafica.

Solo entra en las estadisticas el tiempo en movimiento (velocidad >= 3 km/h).
Las paradas, los semaforos y la pata de cabra no ensucian el perfil. La grafica
no inventa datos durante un hueco del sensor: el hueco se cuenta aparte.

Los archivos viven en la carpeta privada de la app (`recorridos/`) y se pueden
borrar desde la app o al desinstalarla.

## Grafica temporal

En el detalle, debajo de las metricas, aparece la grafica del recorrido:

- Horizontal: tiempo.
- Vertical: escala fija de **±30°**, con el **0 en el centro**. El eje X
  (inclinacion lateral) lleva los negativos (izquierda) arriba y los positivos
  (derecha) abajo; el eje Y (cabeceo/culeo) lleva los positivos (cabeceo) arriba
  y los negativos (culeo) abajo.
- La linea de inclinacion lateral usa la misma escala de color que las barras
  de la pantalla principal: verde 0-15°, amarillo 15-20°, naranja 20-25° y rojo
  25-30°.
- Linea de cabeceo (eje Y), discontinua: misma escala ±30°, coloreada por
  valor absoluto: verde 0-10°, amarillo 10-20° y rojo desde 20°.
- Linea azul fina: velocidad, con una escala a la derecha en km/h que se
  autoajusta a la velocidad maxima del recorrido y muestra valores intermedios
  (cinco marcas, de 0 al techo).
- Con el GPS activo durante la grabacion se guardan la primera y la ultima
  coordenada valida (`start_lat`/`start_lon` y `end_lat`/`end_lon` en el JSON).
  El boton `VER EN GOOGLE MAPS` abre la ruta entre ambas en
  Google Maps; en recorridos antiguos sin coordenadas queda desactivado.

El eje de tiempo crece con el recorrido. Con dos dedos se hace zoom y
arrastrando se mueve la zona visible; `VER TODO` vuelve a la ruta completa.

La serie se guarda en el JSON resumido con una muestra cada 5 segundos. Los
recorridos antiguos sin serie muestran "Sin datos de evolucion".

## Cierre automatico tras un SOS

Si la cuenta atras del SOS termina y el aviso empieza a salir, el recorrido se
cierra solo **30 segundos despues**:

- La cuenta atras dura 30 s; el cierre ocurre 30 s despues de que termine, no
  del golpe.
- Si la cuenta atras se cancela, la grabacion continua.
- Solo se cierra el recorrido: el monitor, el SOS y el seguimiento de ubicacion
  siguen funcionando.
- El resumen se marca con `closed_by_sos` y en el historial aparece un aviso
  rojo `SOS`, para distinguirlo de un DETENER manual.
- El GPS vuelve a su intervalo normal de vigilancia; el seguimiento de la
  ubicacion del SOS sigue recibiendo los fixes que lleguen.
## Borrar recorridos

- En el detalle: `BORRAR RECORRIDO` pide confirmacion y elimina el CSV y el JSON
  de ese recorrido.
- En la lista: `BORRAR TODOS LOS RECORRIDOS` pide confirmacion y borra todos los
  recorridos cerrados. Una grabacion en curso no se toca: su archivo `.part`
  sigue hasta que pulses DETENER.
- El borrado es local e inmediato; no hay papelera ni copia en la nube.

## Limites

- El sensor debe ir montado con el eje X en el plano transversal de la moto y
  el eje Y en el longitudinal, como en WitMotion: el angulo Y (Pitch) mide la
  inclinacion lateral (`-izquierda/+derecha`) y el angulo X (Roll) el
  cabeceo/culeo. Si el montaje esta girado, los ejes se mezclan.
- La calibracion define el 0. Si se mueve el sensor, hay que recalibrar.
- La velocidad en MOTO viene del GPS; en un tunel o sin cobertura puede faltar.
- No sustituye a la conduccion atenta. El analisis se hace con la moto parada.
- No cambia el umbral de vuelco (35-50 grados; 50 por defecto) ni el camino del
  SOS. El `UMBRAL CABECEO` (25-50 grados; 50 por defecto) solo muestra la
  alerta `CABECEO PELIGROSO` y no abre cuenta atras ni SOS.
