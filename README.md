# Polis

Herramienta para organizaciones (políticas o de cualquier tipo) **sin servidores**.
Cada móvil es un nodo: guarda y comparte transacciones firmadas (un *tangle*) y
trozos de archivos cifrados, al estilo torrent.

## Funciones

- **Cifrado poscuántico**: todos los repartos de claves, mensajes directos, solicitudes y conexiones usan
  cifrado híbrido X25519 + ML-KEM-768, así que lo guardado en el tangle resiste a ordenadores cuánticos futuros.
- **Identidad** `@usuario`: claves Ed25519/X25519/ML-KEM-768 generadas en el móvil, guardadas con el Android Keystore.
  Copia de seguridad cifrada con contraseña (scrypt + ChaCha20-Poly1305).
- **Tangle**: transacciones firmadas que aprueban 1–2 anteriores, con prueba de trabajo anti-spam.
  Registro de `@usuarios` y `#organizaciones` (gana el primero en el grafo).
- **Organizaciones**: cargos con rango y permisos (preset político o genérico), color y logo propios.
  Cada miembro usa un seudónimo por organización; todo el contenido va cifrado y la clave rota al expulsar.
- **Mensajes directos** entre personas, en la misma lista que las organizaciones: sellados para el destinatario
  (con copia propia sellada), publicados por una clave de un solo uso (desde fuera no se sabe quién escribe a quién),
  con adjuntos, solicitudes de desconocidos y bloqueo.
- **Mesas de debate** con fotos (10 MB), documentos (25 MB) y vídeos cortos (40 MB) en trozos cifrados de 256 KB.
- **Votaciones**: en cada una se elige voto **secreto** (firmas de anillo enlazables LSAG sobre P-256: prueban
  que el votante está en el censo sin revelar quién es e impiden votar dos veces) o **nominal**; opciones
  múltiples, duración y rango mínimo.
- **Contabilidad**: movimientos y facturas cifrados con una **clave de finanzas** que solo reciben quienes
  tienen permiso de ver las cuentas (se rota cuando alguien lo pierde). Escáner de documentos, OCR en el
  dispositivo y detección automática de importe, IVA, fecha, NIF, nº de factura y emisor. Anulaciones
  auditables y exportación CSV.
- **Red sin servidores**:
  - **Tor activado por defecto**: cada dispositivo publica su propio servicio `.onion` estable; las conexiones
    por internet van solo a direcciones `.onion`, la IP nunca se revela y funciona tras CGNAT/datos móviles.
    En modo Tor no se usan la DHT ni UPnP.
  - **Descubrimiento global sin servidores**: un tablón de entrada en la DHT pública de BitTorrent donde cada nodo
    deja su dirección `.onion`; así todos forman una única red y se puede buscar a cualquiera por @usuario.
    Se puede desactivar.
  - **Código de contacto** (QR o enlace firmado) para escribir a alguien sin directorio ni organización.
  - Wi-Fi local: descubrimiento automático.
  - Sin Tor (opcional): puntos de encuentro secretos en la DHT pública de BitTorrent (por organización, rotan cada día,
    y por invitación), apertura de puerto UPnP, IPv6 directo y reenvío de trozos a través de nodos intermedios.
  - Invitaciones por QR o código `polis1:…`.
- **Bloqueo de la app** a elegir: huella/cara (con el bloqueo del móvil como alternativa) o PIN propio
  (hash scrypt, esperas crecientes tras 5 fallos), rebloqueo configurable y ocultación en capturas y recientes.
- **Segundo plano**: servicio de sincronización con avisos de novedades; si Android lo limita, la app pide activarlo.

## Límites conocidos

- Por Tor, la primera conexión con un miembro puede tardar hasta un minuto y los archivos grandes van más lentos.
- La app incluye Tor y OCR nativos solo para ARM (móviles reales), no para emuladores x86.

## Estructura

- `core/` — Kotlin Multiplatform: criptografía, tangle, estado, trozos, protocolo y nodo.
  Se prueba en JVM (`./gradlew :core:jvmTest`).
- `composeApp/` — interfaz en Compose Multiplatform (Android; iOS preparado).

## Seguridad

Ver [SECURITY.md](SECURITY.md) para el modelo de amenazas y los límites conocidos.

### Firma de las releases (importante)

Las releases se firman con una clave **privada** si existen estos secretos en GitHub
(*Settings → Secrets and variables → Actions*):

- `POLIS_KEYSTORE_B64`: el almacén de claves en base64 (`base64 -w0 polis.jks`)
- `POLIS_KEYSTORE_PASSWORD`, `POLIS_KEY_ALIAS` y `POLIS_KEY_PASSWORD`

Para crear la clave: `keytool -genkeypair -keystore polis.jks -alias polis -keyalg RSA -keysize 4096 -validity 10000`.
Guarda `polis.jks` y sus contraseñas fuera del repositorio: quien los tenga puede publicar actualizaciones.
Sin esos secretos se usa la clave de pruebas, que es pública.

## Compilar

Requiere JDK 17 y el SDK de Android (Android Studio lo trae).

```
./gradlew :composeApp:assembleDebug
```

El APK queda en `composeApp/build/outputs/apk/debug/`. GitHub Actions lo compila en cada
push y lo publica como artefacto `polis-debug-apk`.
