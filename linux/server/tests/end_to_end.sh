#!/bin/sh
# Test pattern -> software encoder -> OCL Protocol -> simulated phone, which decodes the video and checks everything.
# end_to_end.sh CLIENT SIMULATOR [simulator options]
client=$1
simulator=$2
shift 2
home=$(mktemp -d) || exit 1
config=$home/client.conf
export XDG_CONFIG_HOME="$home"  # pairing must not touch the user's own files
client_pid=
end=-INT
[ -z "$MSYSTEM" ] || end=-KILL  # a program of Windows need not notice the other
trap '[ -n "$client_pid" ] && kill "$end" "$client_pid" 2>/dev/null; rm -rf "$home"' EXIT

port=$((20000 + $$ % 20000))
for attempt in 1 2 3 4 5; do
    echo "wifi_port = $((port + 7))" >"$config"
    "$client" run --test-pattern --port "$port" --encoder software --no-joycons --verbose --config "$config" &
    client_pid=$!
    "$simulator" --port "$port" "$@"
    result=$?
    kill "$end" "$client_pid"
    wait "$client_pid"
    client_result=$?
    client_pid=
    [ "$result" -eq 3 ] || break  # 3: somebody else uses the port
    port=$((port + 101))
done
[ "$result" -eq 0 ] || exit "$result"
if [ "$client_result" -ne 0 ] && [ -z "$MSYSTEM" ]; then
    echo "The client ended with $client_result" >&2
    exit 1
fi
