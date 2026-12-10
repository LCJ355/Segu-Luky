# Perfil de inclinaciones por recorrido

Funcion local para ver como inclina la moto a cada velocidad. No usa cuentas,
servidores ni servicios externos.

## Requisitos

- `TIPO DE VEHICULO` en **MOTO**.
- WT9011DCL-BT50 **conectado y calibrado** con la moto vertical.
- GPS con permiso de ubicacion para tener velocidad y distancia.
- Monitor de seguridad: si esta parado, al pulsar `GRABAR RECORRIDO` se enciende
  tambien el monitor.

El boton `RECORRIDO` aparece debajo de `MODO`, en la portada, solo cuando el
sensor esta conectado y calibrado. Si el sensor se desconecta, el boton se
oculta; una grabacion en curso se puede detener desde la pantalla de recorridos.

## Uso

1. Entra en `RECORRIDO`.
2. Pulsa `GRABAR RECORRIDO`. La grabacion es manual.
3. Al terminar, pulsa `DETENER RECORRIDO`.
4. Abre el recorrido en la lista para ver el resumen y la grafica temporal.
5. `COMPARTIR CSV` abre el selector de Android; el archivo no sale solo.

## Que se guarda

Un CSV por recorrido, con una fila cada 0,5 s:

```
t_ms,lean_deg,speed_kmh
0,12.345,48.20
500,-8.500,
```

- `t_ms`: tiempo desde el inicio.
- `lean_deg`: inclinacion relativa a la calibracion; positivo = derecha.
- `speed_kmh`: ultima velocidad GPS fresca; vacio si no hay dato.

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
- Vertical: inclinacion, con escala fija de **±30°**. El **0 queda en el centro**;
  hacia arriba van los valores negativos (izquierda) y hacia abajo los positivos
  (derecha).
- La inclinacion usa la misma escala de color que las barras de la pantalla
  principal: verde 0-15°, amarillo 15-20°, naranja 20-25° y rojo 25-30°.
- Puntos grises: velocidad, con su escala a la derecha en km/h.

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

- El sensor debe ir montado con el eje X en el plano transversal de la moto.
  Si el montaje esta girado, la inclinacion X se mezcla con el cabeceo.
- La calibracion define el 0. Si se mueve el sensor, hay que recalibrar.
- La velocidad en MOTO viene del GPS; en un tunel o sin cobertura puede faltar.
- No sustituye a la conduccion atenta. El analisis se hace con la moto parada.
- No cambia el umbral de vuelco (35-50 grados; 50 por defecto) ni el camino del SOS.
