package org.matsim.analysis;

import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.population.Leg;
import org.matsim.api.core.v01.population.Person;
import org.matsim.api.core.v01.population.Plan;
import org.matsim.core.router.TripStructureUtils;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.population.io.PopulationReader;
import org.matsim.core.scenario.ScenarioUtils;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/** Entry point for the separate 500-iteration and 100-iteration analyses. */
public final class SpeedLimitPopulationAnalysis {
    private SpeedLimitPopulationAnalysis() {}
    public static void main(String[] args) throws IOException {
        if (args.length > 0 && "--extreme-details".equals(args[0])) {
            Path directory = args.length > 1 ? Path.of(args[1]) : Path.of("output", "analysis", "extreme-100");
            System.out.println("ANALYSIS: 100-iteration extremes; output: " + directory.toAbsolutePath());
            writeExtremeComparison(directory);
            PopulationReactionDetailedAnalysis.main(new String[]{"--extreme-details", directory.toString()});
            return;
        }
        if (args.length > 0 && args[0].startsWith("--")) {
            throw new IllegalArgumentException("Use no arguments for 500 iterations, or --extreme-details for 100.");
        }
        Path directory = args.length == 0 ? Path.of("output", "analysis", "500") : Path.of(args[0]);
        System.out.println("ANALYSIS: 500-iteration policies; output: " + directory.toAbsolutePath());
        PopulationReactionDetailedAnalysis.main(new String[]{directory.toString()});
    }

    private static void writeExtremeComparison(Path directory) throws IOException {
        String[] runs = {"baseline-100", "speed-extreme-100-retry",
            "roadpricing-extreme-100", "pt-frequency-extreme-100"};
        Map<String, GroupStatistics> results = new LinkedHashMap<>();
        for (String run : runs) {
            Path plans = Path.of("output", run, "dresden-v1.1-1pct.output_plans.xml.zst");
            if (!Files.isRegularFile(plans)) {
                throw new IOException("Plans file not found: " + plans.toAbsolutePath());
            }
            System.out.println("INPUT PLANS: " + plans.toAbsolutePath());
            Scenario scenario = ScenarioUtils.createScenario(ConfigUtils.createConfig());
            new PopulationReader(scenario).readFile(plans.toString());
            GroupStatistics value = new GroupStatistics();
            for (Person person : scenario.getPopulation().getPersons().values()) {
                if (!"person".equals(person.getAttributes().getAttribute("subpopulation"))) continue;
                Plan plan = person.getSelectedPlan();
                if (plan == null) continue;
                value.persons++;
                var trips = TripStructureUtils.getTrips(plan);
                if (!trips.isEmpty()) value.personsWithTrips++;
                for (var trip : trips) {
                    String mode = identifyMainMode(trip.getLegsOnly());
                    // Stop rather than silently change the denominator for unexpected modes.
                    if ("other".equals(mode)) {
                        throw new IllegalStateException("Unknown main mode in " + run
                            + " for person " + person.getId());
                    }
                    value.addTrip(mode);
                }
            }
            if (value.totalTrips == 0) {
                throw new IllegalStateException("No person trips found in " + run);
            }
            results.put(run, value);
        }
        Files.createDirectories(directory);
        Path target = directory.resolve("extreme-test-100-comparison.csv");
        GroupStatistics baseline = results.get("baseline-100");
        try (BufferedWriter writer = Files.newBufferedWriter(target)) {
            writer.write("scenario,subpopulation,iterations,sample_fraction,persons_sample,"
                + "persons_with_trips_sample,total_trips_sample,car_trips_sample,pt_trips_sample,"
                + "ride_trips_sample,bike_trips_sample,walk_trips_sample,total_trips_scaled_100pct,"
                + "car_trips_scaled_100pct,pt_trips_scaled_100pct,car_share_pct,pt_share_pct,"
                + "car_share_change_pp,pt_share_change_pp,car_trips_change_sample");
            writer.newLine();
            for (var entry : results.entrySet()) {
                GroupStatistics v = entry.getValue();
                double carShare = 100.0 * v.carTrips / v.totalTrips;
                double ptShare = 100.0 * v.ptTrips / v.totalTrips;
                writer.write(String.format(java.util.Locale.ROOT,
                    "%s,person,100,0.01,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.6f,%.6f,%.6f,%.6f,%d",
                    entry.getKey(), v.persons, v.personsWithTrips, v.totalTrips, v.carTrips,
                    v.ptTrips, v.rideTrips, v.bikeTrips, v.walkTrips, v.totalTrips * 100,
                    v.carTrips * 100, v.ptTrips * 100, carShare, ptShare,
                    carShare - 100.0 * baseline.carTrips / baseline.totalTrips,
                    ptShare - 100.0 * baseline.ptTrips / baseline.totalTrips,
                    v.carTrips - baseline.carTrips));
                writer.newLine();
            }
        }
        System.out.println("Extreme-test comparison written to: " + target.toAbsolutePath());
    }
	private static String identifyMainMode(List<Leg> legs) {

		boolean containsPt = legs.stream()
			.anyMatch(leg ->
				"pt".equals(leg.getMode())
					|| "transit_walk".equals(leg.getMode())
			);

		if (containsPt) {
			return "pt";
		}

		boolean containsCar = legs.stream()
			.anyMatch(leg -> "car".equals(leg.getMode()));

		if (containsCar) {
			return "car";
		}

		boolean containsRide = legs.stream()
			.anyMatch(leg -> "ride".equals(leg.getMode()));

		if (containsRide) {
			return "ride";
		}

		boolean containsBike = legs.stream()
			.anyMatch(leg -> "bike".equals(leg.getMode()));

		if (containsBike) {
			return "bike";
		}

		boolean containsWalk = legs.stream()
			.anyMatch(leg ->
				"walk".equals(leg.getMode())
					|| "non_network_walk".equals(leg.getMode())
			);

		if (containsWalk) {
			return "walk";
		}

		return "other";
	}
	private static final class GroupStatistics {

		private long rideTrips;
		private long persons;
        private long personsWithTrips;
		private long totalTrips;
		private long carTrips;
		private long ptTrips;
		private long bikeTrips;
		private long walkTrips;

		private void addTrip(String mode) {
			switch (mode) {
				case "car" -> {
					carTrips++;
					totalTrips++;
				}
				case "pt" -> {
					ptTrips++;
					totalTrips++;
				}
				case "ride" -> {
					rideTrips++;
					totalTrips++;
				}
				case "bike" -> {
					bikeTrips++;
					totalTrips++;
				}
				case "walk" -> {
					walkTrips++;
					totalTrips++;
				}
				default -> {
					// Other modes are currently excluded.
				}
			}
		}
	}
}
