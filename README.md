# Polis

Herramienta para organizaciones (políticas o de cualquier tipo) **sin servidores**.
Cada móvil es un nodo: guarda y comparte transacciones firmadas (un *tangle*) y
trozos de archivos cifrados, al estilo torrent.

## Estado (fase 1: núcleo)

- **Identidad** `@usuario`: claves Ed25519 (firma) y X25519 (cifrado) generadas en el móvil;
  en Android se guardan cifradas con una clave del Android Keystore.
- **Tangle**: cada transacción aprueba 1–2 anteriores, lleva prueba de trabajo anti-spam y firma.
  El registro de `@usuarios` y `#organizaciones` se resuelve con un orden determinista
  (gana el primero en el grafo).
- **Organizaciones** `#nombre`: quien la crea queda como administración. Cargos con rango y
  permisos (preset político: Presidencia, Secretaría General, Secretaría de Organización,
  Tesorería, Portavoz, Comisión Ejecutiva, Militante, Simpatizante; o genérico).
- **Privacidad**: todo el contenido interno va cifrado con la clave de la organización
  (ChaCha20-Poly1305). Cada miembro usa un seudónimo distinto por organización, así que
  desde fuera no se ve quién pertenece a qué. Al expulsar a alguien la clave rota.
- **Mesas de debate** con adjuntos: fotos (10 MB), documentos (25 MB), vídeos cortos (40 MB),
  troceados en bloques de 256 KB cifrados e identificados por su hash.
- **Red P2P**: canal cifrado y autenticado (X25519 + Ed25519 + ChaCha20-Poly1305),
  descubrimiento automático en la Wi-Fi local, conexión manual por `ip:puerto`
  e invitaciones `polis1:…`. Los nodos que no son miembros retransmiten sin poder leer.

## Próximas fases

1. Red por internet sin servidores: DHT pública de BitTorrent para encontrarse,
   *hole punching*, retransmisión por otros miembros y Tor como último recurso;
   Bluetooth/Wi-Fi Direct sin internet; sincronización en segundo plano.
2. Votaciones (nominal o secreta verificable, configurable).
3. Contabilidad y tickets (incidencias/tareas y justificantes de gasto).
4. Lectura de invitaciones por QR, copia de seguridad de la identidad, iOS.

## Estructura

- `core/` — Kotlin Multiplatform: criptografía, tangle, estado, trozos, protocolo y nodo.
  Se prueba en JVM (`./gradlew :core:jvmTest`).
- `composeApp/` — interfaz en Compose Multiplatform (Android; iOS preparado).

## Compilar

Requiere JDK 17 y el SDK de Android (Android Studio lo trae).

```
./gradlew :composeApp:assembleDebug
```

El APK queda en `composeApp/build/outputs/apk/debug/`. GitHub Actions lo compila en cada
push y lo publica como artefacto `polis-debug-apk`.
