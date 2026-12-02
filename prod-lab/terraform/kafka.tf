# Kafka: a message log. The apps publish "order" events; the workers consume them later.
# One broker, no ZooKeeper (KRaft mode). 3 partitions per topic, so up to 3 workers can share the work.
resource "docker_image" "kafka" {
  name         = "apache/kafka:3.9.0"
  keep_locally = true # "terraform destroy" removes the containers but keeps the downloaded image
}

resource "docker_container" "kafka" {
  name  = "kafka"
  image = docker_image.kafka.image_id

  env = [
    "KAFKA_NODE_ID=1",
    "KAFKA_PROCESS_ROLES=broker,controller",
    "KAFKA_CONTROLLER_QUORUM_VOTERS=1@kafka:9093",
    "KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER",
    # Containers use kafka:9092; your laptop uses localhost:9094
    "KAFKA_LISTENERS=INTERNAL://:9092,CONTROLLER://:9093,EXTERNAL://:9094",
    "KAFKA_ADVERTISED_LISTENERS=INTERNAL://kafka:9092,EXTERNAL://localhost:9094",
    "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT,EXTERNAL:PLAINTEXT",
    "KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL",
    "KAFKA_NUM_PARTITIONS=3",
    "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1",
    "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1",
    "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1",
    "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0",
  ]

  ports {
    internal = 9094
    external = 9094
  }

  networks_advanced {
    name = docker_network.lab.id
  }
}
