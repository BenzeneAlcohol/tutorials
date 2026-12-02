package lab;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;

import java.time.Duration;
import java.util.List;
import java.util.Properties;

/**
 * A background worker. Terraform runs several copies (worker-1, worker-2, ...).
 * They all join the same consumer group, so Kafka shares the "orders" events between them:
 * each event is handled by exactly one worker.
 */
public class Worker {

    public static void main(String[] args) {
        String workerName = System.getenv("INSTANCE_NAME");

        Properties props = new Properties();
        props.put("bootstrap.servers", System.getenv("KAFKA_BOOTSTRAP"));
        props.put("group.id", "order-workers");
        props.put("key.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        props.put("value.deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props);
        consumer.subscribe(List.of("orders"));

        System.out.println(workerName + " waiting for orders...");
        while (true) {
            ConsumerRecords<String, String> records = consumer.poll(Duration.ofSeconds(1));
            for (ConsumerRecord<String, String> record : records) {
                // A real worker would send the confirmation email, update analytics, etc.
                System.out.println(workerName + " handled [partition " + record.partition() + "] " + record.value());
            }
        }
    }
}
