package payout;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import org.springframework.stereotype.Component;

@Component
class MutableClock extends Clock {

	static final ZoneId ZONE = ZoneId.of("Europe/Berlin");

	private volatile Clock delegate = Clock.system(ZONE);

	void set(LocalDate today) {
		delegate = Clock.fixed(today.atStartOfDay(ZONE).toInstant(), ZONE);
	}

	void reset() {
		delegate = Clock.system(ZONE);
	}

	@Override
	public ZoneId getZone() {
		return delegate.getZone();
	}

	@Override
	public Instant instant() {
		return delegate.instant();
	}

	@Override
	public Clock withZone(ZoneId zone) {
		return delegate.withZone(zone);
	}

}
