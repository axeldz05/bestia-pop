#!/usr/bin/env bash
set -e

# Colored Output
GREEN='\033[0;32m'
CYAN='\033[0;36m'
YELLOW='\033[1;33m'
RED='\033[0;31m'
NC='\033[0m' # No Color

USAGE="Uso: $0 [OPCIONES]

Compilación e instalación:
  --debug, -d               (por defecto) Compila assembleDebug e instala en el dispositivo.
  --release, -r             Compila assembleRelease (firmado) e instala en el dispositivo.
  -s, --device <SERIAL|IP>  Especifica el dispositivo de destino si hay varios conectados.

Conexión e instalación directa por Wi-Fi (sin cables):
  -w, --wifi                Auto-detecta el celular en la red Wi-Fi y su puerto, conecta e instala.
                            (No necesitás escribir IP ni puerto si es el único en la red).
  -c, --connect [IP[:PUERTO]]
                            Conecta por Wi-Fi e instala. Si solo pasás la IP (ej: $0 -c 192.168.0.10),
                            detecta automáticamente el puerto de Depuración inalámbrica.
                            Ej: $0 --connect 192.168.0.10
                            Ej: $0 --release --connect 192.168.0.10:37083

Comandos de conveniencia Wi-Fi (configuración rápida sin instalar):
  -C, --connect-only [IP[:PUERTO]]
                            Solo conecta al dispositivo por Wi-Fi sin compilar ni instalar.
  -p, --pair <IP:PUERTO> [CÓDIGO]
                            Empareja un dispositivo por Depuración inalámbrica (Android 11+).
                            Requerido solo la primera vez para autorizar la PC sin cable.
  -t, --tcpip [PUERTO]      Activa modo TCP/IP en el dispositivo USB (puerto 5555 por defecto).
  -D, --disconnect [IP[:PUERTO]]
                            Desconecta dispositivo(s) Wi-Fi (o todos si no se indica IP).
  -l, --devices             Lista los dispositivos detectados por ADB.
  -h, --help                Muestra esta ayuda."

# Check ADB first
if ! command -v adb &> /dev/null; then
    if [ -f "/opt/android-sdk/platform-tools/adb" ]; then
        export PATH="/opt/android-sdk/platform-tools:$PATH"
    else
        echo -e "${RED}ADB no encontrado. Asegurate de tener adb instalado.${NC}"
        exit 1
    fi
fi

BUILD_TYPE="debug"
TARGET_DEVICE=""
CONNECT_TARGET=""
PAIR_TARGET=""
PAIR_CODE=""
TCPIP_PORT=""
ACTION=""

# Load credentials/settings from .env if present
ENV_ANDROID_IP=""
ENV_ANDROID_PORT=""
ENV_PAIR_CODE=""
if [ -f ".env" ]; then
  ENV_ANDROID_IP=$(grep -iE "^[[:space:]]*(export[[:space:]]+)?(ANDROID[ _-]?IP)[[:space:]]*[:=]" .env | head -n 1 | sed -E 's/^[^:=]+[:=][[:space:]]*//' | tr -d '\r\n')
  ENV_ANDROID_PORT=$(grep -iE "^[[:space:]]*(export[[:space:]]+)?(ANDROID[ _-]?PORT)[[:space:]]*[:=]" .env | head -n 1 | sed -E 's/^[^:=]+[:=][[:space:]]*//' | tr -d '\r\n')
  ENV_PAIR_CODE=$(grep -iE "^[[:space:]]*(export[[:space:]]+)?(WIFI[ _-]?DEBUGGING[ _-]?CODE|PAIR[ _-]?CODE)[[:space:]]*[:=]" .env | head -n 1 | sed -E 's/^[^:=]+[:=][[:space:]]*//' | tr -d '\r\n')
fi

resolve_wifi_target() {
  local target="$1"
  local script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
  local discover_py="$script_dir/scripts/adb-wifi-discover.py"

  if [ "$target" = "auto" ] || [ -z "$target" ]; then
    echo -e "${YELLOW}Buscando dispositivo con Depuración inalámbrica en la red Wi-Fi...${NC}" >&2
    if [ -f "$discover_py" ] && command -v python3 &>/dev/null; then
      local discovered
      discovered=$(python3 "$discover_py" 2>/dev/null || true)
      if [ -n "$discovered" ]; then
        echo -e "${GREEN}Dispositivo detectado automáticamente: ${CYAN}${discovered}${NC}" >&2
        echo "$discovered"
        return 0
      fi
    fi
    echo -e "${RED}No se detectó ningún dispositivo con Depuración inalámbrica en la red Wi-Fi.${NC}" >&2
    echo -e "${YELLOW}Asegurate de que 'Depuración inalámbrica' esté activada en Opciones de desarrollador.${NC}" >&2
    return 1
  fi

  if [[ "$target" != *:* ]]; then
    echo -e "${YELLOW}Detectando puerto de Depuración inalámbrica en ${target}...${NC}" >&2
    if [ -f "$discover_py" ] && command -v python3 &>/dev/null; then
      local discovered
      discovered=$(python3 "$discover_py" "$target" 2>/dev/null || true)
      if [ -n "$discovered" ]; then
        echo -e "${GREEN}Puerto detectado: ${CYAN}${discovered}${NC}" >&2
        echo "$discovered"
        return 0
      fi
    fi
    echo "${target}:5555"
    return 0
  fi

  echo "$target"
  return 0
}

connect_wifi_device() {
  local endpoint="$1"
  echo -e "\n${YELLOW}Conectando a ${endpoint} por Wi-Fi...${NC}"
  set +e
  local out
  out=$(adb connect "$endpoint" 2>&1)
  local rc=$?
  set -e
  echo "$out"

  # Check if device is in offline state
  local dev_state
  dev_state=$(adb devices | grep -E "^${endpoint}[[:space:]]" | awk '{print $2}' || true)
  if [ "$dev_state" = "offline" ]; then
    adb disconnect "$endpoint" >/dev/null 2>&1 || true
    echo -e "\n${RED}El dispositivo se conectó pero figura en estado 'offline' (no autorizado / sin emparejar).${NC}"
    echo -e "${YELLOW}Como no se usa cable USB, necesitás emparejarlo por Wi-Fi una única vez:${NC}"
    echo -e "  1. En tu celular: Opciones de desarrollador > Depuración inalámbrica > Vincular dispositivo con código."
    echo -e "  2. Mirá el puerto de vinculación y el código de 6 dígitos que muestra el celular."
    echo -e "  3. Ejecutá en la PC: ${CYAN}$0 --pair <IP:PUERTO_PAIR> <CÓDIGO>${NC}"
    echo -e "${CYAN}Una vez hecho esto una sola vez, la PC quedará autorizada para siempre.${NC}"
    return 1
  fi

  if echo "$out" | grep -qiE "connected to|already connected"; then
    echo -e "${GREEN}Conexión Wi-Fi establecida con ${endpoint}.${NC}"
    return 0
  else
    echo -e "${RED}Error al conectar a ${endpoint}.${NC}"
    echo -e "${YELLOW}Verificá que el celular esté en la misma red Wi-Fi y con Depuración inalámbrica activa.${NC}"
    return 1
  fi
}

while [ $# -gt 0 ]; do
  case "$1" in
    --release|-r)
      BUILD_TYPE="release"
      shift
      ;;
    --debug|-d)
      BUILD_TYPE="debug"
      shift
      ;;
    --wifi|-w)
      if [ -n "$ENV_ANDROID_IP" ]; then
        if [ -n "$ENV_ANDROID_PORT" ]; then
          CONNECT_TARGET="${ENV_ANDROID_IP}:${ENV_ANDROID_PORT}"
        else
          CONNECT_TARGET="$ENV_ANDROID_IP"
        fi
      else
        CONNECT_TARGET="auto"
      fi
      shift
      ;;
    --connect|-c)
      shift
      if [ -n "${1:-}" ] && [[ "${1:-}" != -* ]]; then
        CONNECT_TARGET="$1"
        shift
      elif [ -n "$ENV_ANDROID_IP" ]; then
        if [ -n "$ENV_ANDROID_PORT" ]; then
          CONNECT_TARGET="${ENV_ANDROID_IP}:${ENV_ANDROID_PORT}"
        else
          CONNECT_TARGET="$ENV_ANDROID_IP"
        fi
        echo -e "${CYAN}Usando objetivo Wi-Fi desde .env: ${CONNECT_TARGET}${NC}"
      else
        CONNECT_TARGET="auto"
      fi
      ;;
    --connect-only|-C)
      shift
      if [ -n "${1:-}" ] && [[ "${1:-}" != -* ]]; then
        CONNECT_TARGET="$1"
        shift
      elif [ -n "$ENV_ANDROID_IP" ]; then
        if [ -n "$ENV_ANDROID_PORT" ]; then
          CONNECT_TARGET="${ENV_ANDROID_IP}:${ENV_ANDROID_PORT}"
        else
          CONNECT_TARGET="$ENV_ANDROID_IP"
        fi
        echo -e "${CYAN}Usando objetivo Wi-Fi desde .env: ${CONNECT_TARGET}${NC}"
      else
        CONNECT_TARGET="auto"
      fi
      ACTION="connect-only"
      ;;
    --pair|-p)
      shift
      if [ -n "${1:-}" ] && [[ "${1:-}" != -* ]]; then
        PAIR_TARGET="$1"
        shift
        if [ -n "${1:-}" ] && [[ "${1:-}" != -* ]]; then
          PAIR_CODE="$1"
          shift
        fi
      elif [ -n "$ENV_ANDROID_IP" ] && [ -n "$ENV_ANDROID_PORT" ]; then
        PAIR_TARGET="${ENV_ANDROID_IP}:${ENV_ANDROID_PORT}"
        PAIR_CODE="${ENV_PAIR_CODE}"
        echo -e "${CYAN}Usando datos de vinculación desde .env: ${PAIR_TARGET}${NC}"
      else
        echo -e "${RED}Error: --pair requiere IP:PUERTO (ej: 192.168.1.45:37123) o definir ANDROID IP y ANDROID PORT en .env${NC}"
        exit 1
      fi
      ACTION="pair"
      ;;
    --tcpip|-t)
      TCPIP_PORT="5555"
      shift
      if [ -n "${1:-}" ] && [[ "${1:-}" =~ ^[0-9]+$ ]]; then
        TCPIP_PORT="$1"
        shift
      fi
      ACTION="tcpip"
      ;;
    --disconnect|-D)
      ACTION="disconnect"
      shift
      if [ -n "${1:-}" ] && [[ "${1:-}" != -* ]]; then
        CONNECT_TARGET="$1"
        shift
      fi
      ;;
    --device|-s)
      if [ -z "${2:-}" ] || [[ "${2:-}" == -* ]]; then
        echo -e "${RED}Error: --device/-s requiere un serial o IP:PUERTO${NC}"
        exit 1
      fi
      TARGET_DEVICE="$2"
      shift 2
      ;;
    --devices|-l)
      ACTION="devices"
      shift
      ;;
    -h|--help)
      echo "$USAGE"
      exit 0
      ;;
    *)
      echo -e "${RED}Opción desconocida: $1${NC}"
      echo "$USAGE"
      exit 1
      ;;
  esac
done

# Handle standalone actions
case "$ACTION" in
  devices)
    echo -e "${YELLOW}Dispositivos detectados por ADB:${NC}"
    adb devices -l
    exit 0
    ;;
  disconnect)
    if [ -n "$CONNECT_TARGET" ]; then
      echo -e "${YELLOW}Desconectando $CONNECT_TARGET...${NC}"
      adb disconnect "$CONNECT_TARGET"
    else
      echo -e "${YELLOW}Desconectando todos los dispositivos Wi-Fi...${NC}"
      adb disconnect
    fi
    exit 0
    ;;
  pair)
    echo -e "${YELLOW}Emparejando con $PAIR_TARGET por Depuración Inalámbrica...${NC}"
    set +e
    if [ -n "$PAIR_CODE" ]; then
      adb pair "$PAIR_TARGET" "$PAIR_CODE"
      PAIR_RC=$?
    else
      adb pair "$PAIR_TARGET"
      PAIR_RC=$?
    fi
    set -e
    if [ "$PAIR_RC" -eq 0 ]; then
      echo -e "${GREEN}¡Emparejamiento exitoso!${NC}"
      echo -e "${CYAN}Ahora mirá la IP y puerto de conexión en tu celular y ejecutá:${NC}"
      echo -e "  $0 --connect <IP:PUERTO_DE_CONEXION>"
    else
      echo -e "${RED}Error al emparejar ($PAIR_RC). Verificá la IP, puerto y código de vinculación.${NC}"
      exit "$PAIR_RC"
    fi
    exit 0
    ;;
  tcpip)
    USB_DEV=$(adb devices | grep -v "List of devices" | grep -v ":" | awk '$2 == "device" { print $1 }' | head -n 1 || true)
    if [ -z "$USB_DEV" ]; then
      USB_DEV=$(adb devices | grep -v "List of devices" | awk '$2 == "device" { print $1 }' | head -n 1 || true)
    fi
    if [ -z "$USB_DEV" ]; then
      echo -e "${RED}No se encontró ningún dispositivo conectado para configurar TCP/IP.${NC}"
      echo -e "${YELLOW}Conectá el dispositivo por USB primero con Depuración USB habilitada.${NC}"
      exit 1
    fi
    echo -e "${YELLOW}Configurando dispositivo $USB_DEV en modo TCP/IP (puerto $TCPIP_PORT)...${NC}"
    set +e
    adb -s "$USB_DEV" tcpip "$TCPIP_PORT"
    TCPIP_RC=$?
    set -e
    if [ "$TCPIP_RC" -ne 0 ]; then
      echo -e "${RED}Error al activar TCP/IP en el dispositivo ($TCPIP_RC).${NC}"
      exit "$TCPIP_RC"
    fi
    sleep 1
    DEVICE_IP=$(adb -s "$USB_DEV" shell "ip route 2>/dev/null | grep -E 'wlan0|wlan' | awk '{for(i=1;i<=NF;i++) if (\$i==\"src\") print \$(i+1)}' | head -n 1" 2>/dev/null | tr -d '\r\n')
    if [ -z "$DEVICE_IP" ]; then
      DEVICE_IP=$(adb -s "$USB_DEV" shell "ip -f inet addr show wlan0 2>/dev/null | grep -oE 'inet [0-9.]+' | awk '{print \$2}' | head -n 1" 2>/dev/null | tr -d '\r\n')
    fi
    if [ -z "$DEVICE_IP" ]; then
      DEVICE_IP=$(adb -s "$USB_DEV" shell "getprop dhcp.wlan0.ipaddress 2>/dev/null" | tr -d '\r\n')
    fi

    if [[ "$DEVICE_IP" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
      echo -e "${GREEN}Modo TCP/IP activado. IP Wi-Fi detectada: ${CYAN}${DEVICE_IP}${NC}"
      echo -e "${YELLOW}Conectando automáticamente por Wi-Fi...${NC}"
      set +e
      adb connect "${DEVICE_IP}:${TCPIP_PORT}"
      set -e
      echo -e "\n${GREEN}¡Listo! Ya podés desconectar el cable USB.${NC}"
      echo -e "${CYAN}Para desplegar podés correr directamente:${NC}"
      echo -e "  $0"
      echo -e "  $0 --release"
    else
      echo -e "\n${GREEN}Modo TCP/IP activado en puerto ${TCPIP_PORT}.${NC}"
      echo -e "${YELLOW}Podés desconectar el cable USB y conectarte con:${NC}"
      echo -e "${CYAN}$0 --connect <IP_DEL_CELULAR>:${TCPIP_PORT}${NC}"
    fi
    exit 0
    ;;
  connect-only)
    TARGET_RESOLVED=$(resolve_wifi_target "$CONNECT_TARGET") || exit 1
    connect_wifi_device "$TARGET_RESOLVED"
    exit $?
    ;;
esac

# If --connect or --wifi was provided for installation, connect first
if [ -n "$CONNECT_TARGET" ]; then
  TARGET_RESOLVED=$(resolve_wifi_target "$CONNECT_TARGET") || exit 1
  connect_wifi_device "$TARGET_RESOLVED" || exit 1
  TARGET_DEVICE="$TARGET_RESOLVED"
fi

echo -e "${CYAN}====================================================${NC}"
echo -e "${CYAN}   Bestia Pop - Build & Deploy (${BUILD_TYPE})        ${NC}"
echo -e "${CYAN}====================================================${NC}"

# Ensure Firebase config exists (real file from Console, or example for local builds)
GOOGLE_SERVICES="app/google-services.json"
if [ ! -f "$GOOGLE_SERVICES" ]; then
    if [ -f "app/google-services.json.example" ]; then
        echo -e "${YELLOW}No app/google-services.json — copying from example (replace with Firebase Console file for real Crashlytics).${NC}"
        cp app/google-services.json.example "$GOOGLE_SERVICES"
    else
        echo -e "${RED}Missing $GOOGLE_SERVICES (and no example). Download it from Firebase Console.${NC}"
        exit 1
    fi
fi

# Check connected device
echo -e "\n${YELLOW}Verificando dispositivos Android conectados por USB/WiFi...${NC}"
AVAILABLE_DEVICES=($(adb devices | grep -v "List of devices" | awk '$2 == "device" { print $1 }' || true))
DEVICE_COUNT=${#AVAILABLE_DEVICES[@]}

if [ "$DEVICE_COUNT" -eq 0 ]; then
    echo -e "${RED}No se encontró ningún dispositivo Android conectado.${NC}"
    echo -e "${YELLOW}Opciones para conectar:${NC}"
    echo -e "  1. Por Wi-Fi: $0 --connect <IP[:PUERTO]>"
    echo -e "  2. Emparejar Wi-Fi (Android 11+): $0 --pair <IP:PUERTO>"
    echo -e "  3. Por USB: conectá el cable, habilitá Depuración USB y reintentá."
    exit 1
fi

if [ -n "$TARGET_DEVICE" ]; then
    DEVICE_FOUND=false
    for d in "${AVAILABLE_DEVICES[@]}"; do
        if [ "$d" = "$TARGET_DEVICE" ]; then
            DEVICE_FOUND=true
            break
        fi
    done
    if [ "$DEVICE_FOUND" = false ]; then
        echo -e "${RED}El dispositivo especificado ($TARGET_DEVICE) no figura como 'device' conectado.${NC}"
        echo -e "${YELLOW}Dispositivos disponibles:${NC}"
        adb devices -l
        exit 1
    fi
    export ANDROID_SERIAL="$TARGET_DEVICE"
elif [ "$DEVICE_COUNT" -eq 1 ]; then
    export ANDROID_SERIAL="${AVAILABLE_DEVICES[0]}"
else
    if [ -n "${ANDROID_SERIAL:-}" ]; then
        echo -e "${CYAN}Usando dispositivo de ANDROID_SERIAL: $ANDROID_SERIAL${NC}"
    else
        MATCHED_ENV_DEVICE=""
        if [ -n "$ENV_ANDROID_IP" ]; then
            for d in "${AVAILABLE_DEVICES[@]}"; do
                if [[ "$d" == ${ENV_ANDROID_IP}:* ]]; then
                    MATCHED_ENV_DEVICE="$d"
                    break
                fi
            done
        fi

        if [ -n "$MATCHED_ENV_DEVICE" ]; then
            export ANDROID_SERIAL="$MATCHED_ENV_DEVICE"
            echo -e "${CYAN}Seleccionando automáticamente dispositivo coincidente con .env: ${ANDROID_SERIAL}${NC}"
        else
            echo -e "${YELLOW}Se detectaron múltiples dispositivos ($DEVICE_COUNT):${NC}"
            adb devices -l | grep -E '\bdevice\b'
            echo -e "\n${RED}Error: Hay más de un dispositivo conectado.${NC}"
            echo -e "${YELLOW}Especificá cuál usar con:${NC}"
            echo -e "  $0 -s <serial|IP:puerto>"
            echo -e "  $0 --connect <IP[:puerto]>"
            exit 1
        fi
    fi
fi

echo -e "${GREEN}Dispositivo destino seleccionado: ${CYAN}${ANDROID_SERIAL}${NC}"
adb devices -l | grep -E "^${ANDROID_SERIAL}[[:space:]]" || true

if [ "$BUILD_TYPE" = "release" ]; then
    if [ ! -f "keystore.properties" ]; then
        echo -e "${YELLOW}No hay keystore.properties — release usará firma debug de fallback.${NC}"
        echo -e "${YELLOW}Para beta firmada: copiá keystore.properties.example → keystore.properties y generá el .jks.${NC}"
    fi
    echo -e "\n${YELLOW}Compilando APK release con Gradle...${NC}"
    ./gradlew assembleRelease
    APK_PATH="app/build/outputs/apk/release/app-release.apk"
else
    echo -e "\n${YELLOW}Compilando APK debug con Gradle...${NC}"
    ./gradlew assembleDebug
    APK_PATH="app/build/outputs/apk/debug/app-debug.apk"
fi

if [ ! -f "$APK_PATH" ]; then
    echo -e "${RED}El archivo APK no se encontró en $APK_PATH${NC}"
    exit 1
fi

# Install APK. Same applicationId for debug/release. With keystore.properties,
# both variants share the release cert (see app/build.gradle.kts) so -r keeps data.
# -d allows versionCode downgrade. If signatures still differ, uninstall the APK
# but keep /data/data (Room, prefs, playlists). Music/BestiaPop survives either way.
PACKAGE="com.bestiapop.android"
echo -e "\n${YELLOW}Instalando APK ${BUILD_TYPE} en el dispositivo...${NC}"
set +e
INSTALL_OUT=$(adb install -r -d "$APK_PATH" 2>&1)
INSTALL_RC=$?
set -e
echo "$INSTALL_OUT"

if [ "$INSTALL_RC" -ne 0 ]; then
    if echo "$INSTALL_OUT" | grep -qiE 'UPDATE_INCOMPATIBLE|signatures do not match|VERSION_DOWNGRADE|UID_CHANGED|INSTALL_FAILED'; then
        echo -e "${YELLOW}Firma o variante distinta (debug↔release). Desinstalando APK y conservando datos de la app (-k)...${NC}"
        echo -e "${CYAN}Se conservan Room/DataStore/playlists. Music/BestiaPop en almacenamiento público también.${NC}"
        # Modern Android ignores `adb uninstall -k` unless using cmd package.
        adb shell cmd package uninstall -k "$PACKAGE" || \
            adb shell pm uninstall -k "$PACKAGE" || \
            adb uninstall -k "$PACKAGE" || true
        set +e
        INSTALL_OUT=$(adb install "$APK_PATH" 2>&1)
        INSTALL_RC=$?
        set -e
        echo "$INSTALL_OUT"
        if [ "$INSTALL_RC" -ne 0 ]; then
            echo -e "${RED}No se pudo instalar sobre datos de otra firma (el dispositivo rechazó -k).${NC}"
            echo -e "${YELLOW}Uninstall total perdería Room/playlists; los audios en Music/BestiaPop se reindexan al abrir.${NC}"
            exit "$INSTALL_RC"
        fi
        echo -e "${GREEN}APK reinstalado conservando datos de la app.${NC}"
    else
        exit "$INSTALL_RC"
    fi
fi

if [ "$BUILD_TYPE" = "debug" ]; then
    echo -e "${YELLOW}Optimizando compilación AOT en el dispositivo (dex2oat) para máximo rendimiento de scroll...${NC}"
    adb shell cmd package compile -m speed -f "$PACKAGE" >/dev/null 2>&1 || true
fi

adb shell cmd appops reset "$PACKAGE" || true
adb shell cmd activity set-bg-restriction-level --user 0 "$PACKAGE" unrestricted || true
adb shell cmd appops set "$PACKAGE" RUN_ANY_IN_BACKGROUND allow || true
adb shell cmd appops set "$PACKAGE" RUN_IN_BACKGROUND allow || true
APP_UID=$(adb shell pm list packages -U "$PACKAGE" 2>/dev/null | grep "$PACKAGE" | head -n 1 | sed -n 's/.*uid:\([0-9]*\).*/\1/p' | tr -d '\r\n')
if [ -n "$APP_UID" ]; then
    adb shell cmd appops set --uid "$APP_UID" RUN_ANY_IN_BACKGROUND allow || true
    adb shell cmd appops set --uid "$APP_UID" RUN_IN_BACKGROUND allow || true
fi
adb shell cmd appops write-settings >/dev/null 2>&1 || true

echo -e "\n${GREEN}Lanzando la aplicación...${NC}"
adb shell am start -n com.bestiapop.android/.MainActivity
# Motorola/Unisoc may flip the app to background_restricted on process start.
adb shell cmd activity set-bg-restriction-level --user 0 "$PACKAGE" unrestricted || true
adb shell cmd appops set "$PACKAGE" RUN_ANY_IN_BACKGROUND allow || true
adb shell cmd appops set "$PACKAGE" RUN_IN_BACKGROUND allow || true
if [ -n "$APP_UID" ]; then
    adb shell cmd appops set --uid "$APP_UID" RUN_ANY_IN_BACKGROUND allow || true
    adb shell cmd appops set --uid "$APP_UID" RUN_IN_BACKGROUND allow || true
fi
adb shell cmd appops write-settings >/dev/null 2>&1 || true

echo -e "\n${GREEN}Instalación y despliegue completados (${BUILD_TYPE}).${NC}"
if [ "$BUILD_TYPE" = "release" ]; then
    echo -e "${CYAN}Para amigos: ./release.sh (APK firmado → GitHub Releases).${NC}"
fi
