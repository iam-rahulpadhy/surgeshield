package com.rahulreigns.surgeshield;

/** Optional CLI for a quick live comparison, without the browser. */
public final class SmokeMain {
    public static void main(String[] args) throws Exception {
        var scenario = args.length == 0 ? Experiment.Scenario.STAMPEDE : Experiment.Scenario.valueOf(args[0]);
        int clients = args.length > 1 ? Integer.parseInt(args[1]) : 48;
        System.out.println(Experiment.compare(scenario, clients, false).json());
    }
}
