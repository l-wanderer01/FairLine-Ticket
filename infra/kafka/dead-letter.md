# 소비에 실패한 이벤트 처리 (Dead Letter Topic)

ticketing-service와 incident-detector는 이벤트 처리에 실패하면 1, 2, 4, 8, 16초 후 30초 간격으로 최대 14회(약 5분) 재시도합니다.
재시도하는 동안 뒤 이벤트의 처리는 늦어집니다. 끝내 실패한 이벤트는 Dead Letter Topic(DLT)에 옮기고 다음 이벤트를 처리합니다.
형식이 잘못된 메시지와 예약이 존재하지 않는 결제 이벤트는 재시도해도 결과가 같으므로 바로 옮깁니다.

| 소비자 | 원본 토픽 | DLT |
| --- | --- | --- |
| ticketing-service | `payment.events.v1` | `payment.events.v1.ticketing-service.DLT` |
| incident-detector | `payment.events.v1` | `payment.events.v1.incident-detector.DLT` |
| incident-detector | `ticketing.events.v1` | `ticketing.events.v1.incident-detector.DLT` |

DLT는 보존 기간 제한이 없습니다(`retention.ms=-1`). 이벤트가 들어오면 서비스 로그에 `moved to dead letter topic`이 ERROR로 남습니다.
DLT를 자동으로 다시 처리하는 기능은 없으므로 원인을 해결한 뒤 아래 절차로 재투입합니다.

## 확인과 재투입

저장소 루트에서 실행합니다. `apache/kafka` 4.x 이미지의 도구 옵션을 기준으로 작성했습니다.

1. 아직 재투입하지 않은 이벤트를 파일로 꺼냅니다. `dlt-replay` 그룹이 읽은 위치를 기억하므로 다음에는 새로 들어온 이벤트만 나옵니다.

   ```bash
   docker compose exec -T kafka sh -c '/opt/kafka/bin/kafka-console-consumer.sh \
     --bootstrap-server localhost:9092 --topic payment.events.v1.ticketing-service.DLT \
     --group dlt-replay --from-beginning --timeout-ms 5000 \
     --formatter-property print.key=true 2>/dev/null' | grep "$(printf '\t')" > dlt.tsv
   ```

2. `dlt.tsv`를 확인하고 재투입하지 않을 행(형식이 잘못된 메시지 등)을 지웁니다. 파일에는 결제 정보가 있으므로 커밋하지 않습니다.
3. 원본 토픽에 다시 넣습니다. 키를 유지하므로 같은 결제의 이벤트는 같은 파티션에 들어갑니다.

   ```bash
   docker compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh \
     --bootstrap-server localhost:9092 --topic payment.events.v1 \
     --reader-property parse.key=true < dlt.tsv
   ```

원본 토픽을 읽는 모든 소비자가 이벤트를 다시 받지만, 이미 처리한 소비자는 Inbox의 `eventId`로 걸러 냅니다.
실패한 처리는 Inbox 기록까지 함께 롤백되므로 재투입한 이벤트는 정상 처리됩니다.
재투입한 이벤트는 같은 결제의 이후 이벤트보다 늦게 처리될 수 있으므로, 예약 상태와 정합성 작업을 확인합니다.
