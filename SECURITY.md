# Modelo de seguridad de Polis

## Qué protege

| Amenaza | Protección |
|---|---|
| Leer el contenido de una organización sin ser miembro | Todo va cifrado (ChaCha20-Poly1305) con la clave de la organización. Los nodos que reenvían no pueden leer nada. |
| Saber quién pertenece a qué organización | Cada miembro usa un seudónimo distinto por organización; los repartos de claves son cajas selladas anónimas. |
| Seguir leyendo tras ser expulsado | La clave rota en cada expulsión; la nueva solo se entrega a quienes quedan. |
| Entregar claves falsas a un miembro | Solo se aceptan claves cuyo hash coincide con un compromiso: el del registro de la organización (epoch 0) o uno publicado, cifrado, por quien tiene permiso para rotar. |
| Suplantar o secuestrar una organización | El `orgId` se deriva de la clave del fundador: nadie más puede publicar un registro con ese id. |
| Robar un @usuario o un #nombre fechando hacia atrás | Ninguna regla depende de "quién llegó primero". Los nombres repetidos se muestran con su huella. |
| Escalar privilegios | Nadie puede asignar, crear ni rebajar cargos iguales o superiores al suyo, ni conceder permisos que no tiene. |
| Saber qué ha votado alguien (voto secreto) | Firmas de anillo enlazables (LSAG, P-256) y autor de un solo uso por papeleta. |
| Votar dos veces | La imagen de clave de cada votante es única por votación. |
| Excluir papeletas al cerrar | El cierre fija la lista de papeletas contadas; cada votante comprueba que la suya está y la app avisa si no. |
| Guardar hoy el tangle y descifrarlo en el futuro con un ordenador cuántico | Todo reparto de claves, mensaje directo, solicitud de ingreso y conexión entre nodos usa cifrado híbrido X25519 + ML-KEM-768 (FIPS 203): habría que romper ambos. El contenido usa ChaCha20-Poly1305 con claves de 256 bits, que ya resiste a ataques cuánticos. |
| Leer o rastrear mensajes directos | Cada mensaje va en dos cajas selladas anónimas (destinatario y copia propia), firmado dentro por el remitente y publicado con una clave de un solo uso: desde fuera no se ve ni quién ni a quién. |
| Spam de desconocidos | Los mensajes de quien no es contacto ni comparte organización llegan como solicitud; se puede bloquear. |
| Ver la contabilidad sin permiso | Clave de finanzas aparte, solo para quien puede ver las cuentas; rota cuando alguien pierde el permiso. |
| Ver quién se conecta con quién | Las identidades viajan cifradas dentro del canal. El anuncio en la red local usa un identificador aleatorio y se desactiva con Tor. |
| Encontrarse sin servidores | Tablón de entrada en la DHT pública de BitTorrent (BEP 44) con direcciones .onion firmadas. Quien lo lee nunca ve IPs. |
| Revelar la IP | Tor activado por defecto: solo conexiones a `.onion`; sin DHT ni UPnP. |
| Saturar un nodo (spam, inundación) | Prueba de trabajo por transacción (más cara para reservar nombres), límites de ritmo por conexión, vetos temporales, límites de conexiones y de tamaño. |
| Llenar el disco con datos ajenos | Solo se guardan los trozos de archivos legítimos de tus organizaciones; el resto solo se reenvía. Tamaños y número de trozos se validan. |
| Instalar malware desde un adjunto | Polis nunca abre instaladores, ejecutables ni páginas web recibidos. |
| Acceso físico al móvil | Bloqueo con huella/cara o PIN; claves y PIN cifrados con el Android Keystore; sin copias en la nube ni transferencia entre móviles; capturas bloqueadas; los archivos abiertos se borran a los 10 minutos. |
| Extraer datos por USB | Las releases son compilaciones no depurables. |

## Límites conocidos

- **Descubrimiento global (activado por defecto, se puede apagar)**: la DHT no funciona por Tor, así que al leer y escribir en el tablón unos pocos nodos de la DHT ven tu IP y que consultas el tablón de Polis. No ven quién eres ni lo que haces. Alguien podría llenar el tablón de basura y dificultar que los nuevos encuentren la red, pero no leer ni falsificar nada. Sin descubrimiento global se conecta solo con invitaciones y códigos de contacto, sin tocar la DHT.

- **Partes aún no poscuánticas** (no afectan a la confidencialidad de lo guardado):
  - Las firmas (Ed25519) garantizan quién escribió cada cosa. Un ordenador cuántico futuro podría falsificar firmas nuevas; habrá que migrar a ML-DSA antes de que exista.
  - El anonimato del **voto secreto** (firmas de anillo sobre P-256) sí podría romperse en el futuro con un ordenador cuántico: alguien que hubiera guardado las papeletas podría saber quién votó qué. Las firmas de anillo poscuánticas aún no están maduras.

- **Sin secreto hacia delante** en mensajes y organizaciones: si alguien robase hoy tus claves privadas, podría leer lo que ya tenga guardado de antes (por eso las claves van protegidas con el Keystore y el bloqueo).

- **Censura por quien cierra una votación**: puede excluir papeletas, pero cada votante afectado lo detecta y la app lo avisa. No puede cambiar el sentido de un voto.
- **Fecha de las transacciones**: la pone su autor. Por eso el cierre de una votación lo fija quien la convocó (o la administración), no el reloj.
- **Miembros con permisos**: quien tiene acceso legítimo (por ejemplo Tesorería) puede filtrar lo que lee. Ningún sistema lo evita.
- **Quien conecta directamente con tu nodo**: puede saber tu identidad pública tras completar el handshake con una identidad propia. Con Tor no ve tu IP.
- **Análisis de tráfico de Tor**: un adversario capaz de observar gran parte de la red Tor podría correlacionar tiempos.
- **Firma de las releases**: si en GitHub no está configurado el secreto `POLIS_KEYSTORE_B64`, las releases se firman con la clave de pruebas, que es pública. Para producción hay que configurar una clave propia (ver README).

## Informar de un problema

Abre una incidencia privada (Security advisory) en el repositorio.
