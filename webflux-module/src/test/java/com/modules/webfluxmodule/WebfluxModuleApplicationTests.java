package com.modules.webfluxmodule;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

// Listener Kafka non avviati: il test non deve entrare nel consumer group del webflux in esecuzione in locale
// (gli ruberebbe gli eventi SSE) né richiedere un broker raggiungibile.
@SpringBootTest(properties = "spring.kafka.listener.auto-startup=false")
class WebfluxModuleApplicationTests {

	@Test
	void contextLoads() {
	}

}
