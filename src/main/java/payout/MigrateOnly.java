package payout;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnProperty(name = "app.migrate-only", havingValue = "true")
class MigrateOnly implements ApplicationRunner {

	@Override
	public void run(ApplicationArguments args) {
		System.exit(0);
	}

}
