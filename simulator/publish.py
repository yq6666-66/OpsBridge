"""Publish a reproducible series to the isolated demo broker only."""
import argparse
import datetime as dt
import json
import os
import uuid

POINTS = (
    ("T-01", "水温", "℃", 24, 28),
    ("Q-01", "流量", "m³/h", 55, 39),
    ("O-01", "溶解氧", "mg/L", 8, 4),
    ("D-01", "压差", "kPa", 22, 52),
    ("L-01", "水位", "cm", 120, 95),
    ("V-01", "电压", "V", 220, 250),
)


def messages(end, keep_alarm):
    cycles = 6 if keep_alarm else 9
    batch = uuid.uuid4().hex
    for i in range(cycles):
        sampled = end - dt.timedelta(minutes=cycles - 1 - i)
        for code, metric, unit, normal, abnormal in POINTS:
            topic = f"opsbridge/demo/points/{code}/readings"
            payload = json.dumps(dict(messageId=f"{batch}-{i}-{code}",
                                      sampledAt=sampled.isoformat(timespec="milliseconds"),
                                      metric=metric, unit=unit,
                                      value=abnormal if 3 <= i <= 5 else normal),
                                 ensure_ascii=False).encode()
            yield topic, payload
            if i == 4:
                yield topic, payload


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--send", action="store_true", help="publish locally with SIM_PASSWORD")
    parser.add_argument("--keep-alarm", action="store_true", help="omit the three recovery cycles")
    args = parser.parse_args()
    if args.send:
        import paho.mqtt.client as mqtt
        client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2)
        client.username_pw_set("simulator", os.environ["SIM_PASSWORD"])
        client.connect("127.0.0.1", 11883)
        client.loop_start()
    try:
        for topic, payload in messages(dt.datetime.now(dt.timezone.utc), args.keep_alarm):
            if args.send:
                response = client.publish(topic, payload, qos=1, retain=False)
                response.wait_for_publish(timeout=10)
                if not response.is_published():
                    raise TimeoutError(topic)
            print(topic, payload.decode())
    finally:
        if args.send:
            client.disconnect()
            client.loop_stop()


if __name__ == "__main__":
    main()
