---
name: android-device-debugging
description: >-
  Guía y catálogo de comandos para depurar en dispositivos Android físicos (USB y Wi-Fi inalámbrico).
  Incluye configuración con .env, consideraciones de energía (Doze/USB vs Wi-Fi), diagnóstico de memoria
  (PSS/LMK/exit-info), inspección de servicios/notificaciones, y simulación de interacción (input/recents/swipe).
---

# BestiaPop — Depuración en Dispositivo Físico (USB y Wi-Fi Inalámbrico)

Guía práctica y comandos probados para investigar rendimiento, consumo de memoria, ciclo de vida de servicios y comportamiento en segundo plano directamente en un dispositivo Android real, ya sea conectado por cable USB o por Wi-Fi (Depuración Inalámbrica de Android 11+ o modo TCP/IP clásico).

---

## 1. Conexión y Depuración por Wi-Fi (Sin Cables)

Tanto el script canónico `./install.sh` como las herramientas de soporte (`scripts/adb-wifi-discover.py`) integran soporte para depuración inalámbrica con auto-detección y lectura de credenciales desde `.env`.

### A. Configuración en `.env` (en la raíz del repositorio)
El archivo `.env` está en `.gitignore` y permite fijar o actualizar los datos del dispositivo para evitar escribirlos en cada comando:

```env
ANDROID IP: 192.168.0.12
ANDROID PORT: 46635
WIFI DEBUGGING CODE: 497605
```
*(También se admiten formatos estándar `ANDROID_IP=192.168.0.12`, `ANDROID_PORT=46635` y `WIFI_DEBUGGING_CODE=497605`).*

### B. Comandos rápidos de conexión y despliegue por Wi-Fi
- **Conectar solo para depurar (sin compilar ni instalar):**
  ```bash
  ./install.sh --connect-only
  ```
  Lee la IP y el puerto desde `.env` automáticamente. Si el puerto cambió, auto-descubre el nuevo puerto activo en el dispositivo.

- **Conectar a una IP específica manualmente:**
  ```bash
  ./install.sh --connect-only 192.168.0.12
  ```

- **Desplegar e instalar directamente por Wi-Fi:**
  ```bash
  ./install.sh --wifi
  # o para release:
  ./install.sh --release --wifi
  ```

- **Vincular por primera vez (Android 11+):**
  1. En el teléfono: *Ajustes > Opciones de desarrollador > Depuración inalámbrica > Vincular dispositivo con código*.
  2. Con el modal abierto en pantalla, si `.env` tiene el puerto de vinculación y el código:
     ```bash
     ./install.sh --pair
     ```
  3. O pasando los parámetros manualmente:
     ```bash
     ./install.sh --pair 192.168.0.12:45063 497605
     ```
  *(Nota: La vinculación se hace una sola vez por PC. Después de vincular, se usa el puerto de conexión principal).*

- **Conexión directa vía ADB (sin `./install.sh`):**
  ```bash
  adb connect 192.168.0.12:46635
  ```

### C. Por qué se desconecta el Wi-Fi y por qué cambia el puerto
1. **Puertos efímeros dinámicos en Android 11+:**
   - Cada vez que se desactiva y vuelve a activar la "Depuración inalámbrica", se reinicia el teléfono o se reconecta a la red Wi-Fi, Android asigna un nuevo puerto aleatorio (rango 30000–50000).
   - El puerto que muestra la ventana de vinculación (código de 6 dígitos) es **exclusivo para emparejar** y solo dura mientras el diálogo esté abierto en el teléfono. El puerto para conectar y depurar es el que figura en la pantalla principal de *Depuración inalámbrica*.
   - Si el puerto cambia, actualizar `ANDROID PORT: <nuevo_puerto>` en `.env` o correr `./install.sh --connect-only` para que `adb-wifi-discover.py` resuelva el puerto abierto.
2. **Suspensión de radio Wi-Fi y pantalla bloqueada:**
   - En Wi-Fi (sin cable de carga), Android puede reducir la energía de la antena Wi-Fi tras unos minutos de pantalla apagada si no hay transferencia activa, provocando que ADB se desconecte (`connection reset` o `offline`).
   - Si necesitás depurar sesiones prolongadas con pantalla apagada, podés mantener el teléfono enchufado a un cargador de pared común (sin USB de PC) o activar *Pantalla activa durante la carga* en Opciones de desarrollador.
3. **Múltiples conexiones / dispositivos fantasma (`more than one device/emulator`):**
   - Si ADB se desconectó y reconectó, pueden quedar registros mDNS duplicados (`adb-xxx._adb-tls-connect._tcp`).
   - Para limpiar todas las sesiones colgadas:
     ```bash
     adb disconnect
     ./install.sh --connect-only
     ```
   - O seleccionar explícitamente el dispositivo destino:
     ```bash
     export ANDROID_SERIAL="192.168.0.12:46635"
     ```

---

## 2. Consideraciones de Energía: USB vs Wi-Fi (Doze y Standby)

> [!WARNING]
> **Diferencia crítica entre USB y Wi-Fi en reposo:**
> - **Conectado por USB:** El dispositivo recibe alimentación (`BATTERY_STATUS_CHARGING`), lo que **desactiva el modo Doze profundo y relaja las restricciones de ahorro de energía**.
> - **Conectado por Wi-Fi (en batería):** El dispositivo entra a Doze profundo y suspende tareas en segundo plano de manera natural cuando la pantalla se apaga. Esto lo convierte en el mejor entorno para probar la estabilidad real de `MusicService`.

### Simular Doze forzado (útil tanto en USB como en Wi-Fi):
```bash
# 1. Simular que el dispositivo está desconectado de la corriente
adb shell dumpsys battery unplug

# 2. Forzar entrada al modo Doze (inactividad profunda)
adb shell dumpsys deviceidle force-idle

# 3. Avanzar pasos de Doze
adb shell dumpsys deviceidle step

# 4. Apagar pantalla para simular reposo completo
adb shell input keyevent KEYCODE_POWER

# 5. RESTAURAR siempre el estado normal al terminar
adb shell dumpsys battery reset
```

---

## 3. Diagnóstico de Memoria y Rendimiento

*(Funciona idéntico vía USB o Wi-Fi)*

### A. Inspección en vivo de memoria (PSS / RSS / Dalvik / Native)
```bash
# Resumen completo de memoria del proceso
adb shell dumpsys meminfo com.bestiapop.android

# Primeras 40 líneas (desglose de Java Heap, Native Heap, Gráficos y PSS Total)
adb shell dumpsys meminfo com.bestiapop.android | head -n 40
```
- **Total PSS:** Memoria real proporcional ocupada. Si sube de 250-300 MB en reproducción normal, investigar Bitmap allocations o colecciones sin acotar.
- **Native Heap vs Dalvik Heap:** Bitmaps en Android 8+ (API 26+) residen en Native Heap. Si Native Heap se dispara, hay Bitmaps sin reciclar o imágenes sin redimensionar.

### B. Historial de salida del proceso (Por qué se cerró la app)
Permite saber exactamente si el sistema cerró el proceso por memoria baja (LMK), actualización o petición del usuario:
```bash
adb shell dumpsys activity exit-info com.bestiapop.android
```
- `REASON_LOW_MEMORY (3)`: El Low Memory Killer cerró el proceso por falta de memoria RAM en el sistema.
- `REASON_OTHER (13) desc='MemAvailable'`: El sistema recortó el proceso para mantener un umbral mínimo de RAM disponible.
- `REASON_USER_REQUESTED (10)`: El usuario descartó la app de la lista de recientes (swipe-away).
- `REASON_CRASH (4)` o `REASON_ANR (6)`: Error fatal o falta de respuesta.

---

## 4. Inspección de Servicios, Foreground y Notificaciones

### A. Verificar si quedan servicios activos en segundo plano
```bash
adb shell dumpsys activity services com.bestiapop.android
```
- Si la app fue cerrada y no debe estar reproduciendo, la salida bajo `ACTIVITY MANAGER SERVICES` debe indicar `(nothing)` o no listar `MusicService` / `WebServerService`.

### B. Verificar notificaciones activas en el sistema
```bash
adb shell dumpsys notification --noredact | grep -i bestiapop
```
- Permite comprobar si la notificación multimedia o de descarga sigue anclada en el shade del sistema.

### C. Inspeccionar tareas activas y recientes (Overview / Recents)
```bash
adb shell dumpsys activity recents | grep -E "Recent #|bestiapop" -A 1 -B 1
```

---

## 5. Simulación de Interacción y Gestor de Tareas (Input / UI)

### A. Botones físicos y multimedia
```bash
# Botón Home (mandar app a segundo plano manteniendo proceso)
adb shell input keyevent KEYCODE_HOME

# Botón Recientes / Gestor de tareas
adb shell input keyevent KEYCODE_APP_SWITCH

# Controles multimedia
adb shell input keyevent KEYCODE_MEDIA_PLAY_PAUSE
adb shell input keyevent KEYCODE_MEDIA_NEXT
adb shell input keyevent KEYCODE_MEDIA_PREVIOUS

# Subir / bajar volumen del sistema
adb shell input keyevent KEYCODE_VOLUME_UP
adb shell input keyevent KEYCODE_VOLUME_DOWN
```

### B. Lanzar la aplicación directamente
```bash
adb shell am start -n com.bestiapop.android/.MainActivity
```

### C. Simular descarte desde el gestor de tareas (Swipe-away)
Para verificar que el servicio se detiene y no resucita como zombie:
```bash
# 1. Abrir vista de aplicaciones recientes
adb shell input keyevent KEYCODE_APP_SWITCH

# 2. Deslizar la tarjeta de la app hacia arriba (ajustar coordenadas según resolución, ej. 1080x2400)
adb shell input swipe 540 1400 540 100 150

# 3. En caso de orientación horizontal (landscape):
adb shell input swipe 1193 450 1193 20 150
```

### D. Volcado de jerarquía visual (para ubicar vistas o textos en pantalla)
```bash
adb shell uiautomator dump /sdcard/screen.xml
adb shell cat /sdcard/screen.xml | grep -o 'content-desc="[^"]*"'
```

---

## 6. Logcat Filtrado y Efectivo

```bash
# Logs canónicos de BestiaPop (reproducción, ciclo de vida, runtime y caídas)
adb logcat -d -v time -s BestiaPop:V BestiaPopPlayback:V BestiaPopLifecycle:V BestiaPopRuntime:V BestiaPopService:V AndroidRuntime:E | tail -n 50

# Ver únicamente excepciones no capturadas (crashes)
adb logcat -d -v time -s AndroidRuntime:E

# Limpiar buffer de logcat antes de una prueba específica
adb logcat -c
```

---

## 7. Transición Rápida USB → Wi-Fi (Modo TCP/IP clásico)

Si en algún momento conectás el teléfono por cable USB y querés pasarlo a Wi-Fi en el puerto estándar 5555:
```bash
./install.sh --tcpip
```
Esto activa el modo TCP/IP (puerto 5555), auto-detecta la IP Wi-Fi del celular y se conecta automáticamente. Luego podés desconectar el cable y operar por Wi-Fi sin puertos dinámicos.

---

## 8. Reglas Obligatorias al Operar con Dispositivo

1. **Instalación:** Desplegar siempre con `./install.sh` (o `./install.sh --release`).
2. **Preservación de datos:** Nunca ejecutar `adb uninstall`, `pm clear` ni borrar las bases de datos de Room o preferencias del usuario.
