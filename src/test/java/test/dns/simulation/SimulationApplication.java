package test.dns.simulation;

import org.springframework.boot.SpringApplication;
import test.dns.Application;

/** Starts the local DNS failure simulation. See SimulationController for the available endpoints. */
public class SimulationApplication {

	public static void main(String[] args) {
		SpringApplication.from(Application::main)
			.with(SimulationConfig.class)
			.withAdditionalProfiles("simulation")
			.run(args);
	}

}
