package isi.iad.solarclean;

import isi.iad.solarclean.model.FarmMap;
import isi.iad.solarclean.util.EventLog;
import jade.core.Profile;
import jade.core.ProfileImpl;
import jade.core.Runtime;
import jade.wrapper.AgentContainer;
import jade.wrapper.AgentController;

/**
 * Point d'entrée : crée la plateforme JADE (conteneur principal) et lance tous les agents.
 *
 * <pre>
 * java -cp "lib/jade.jar:build/classes" isi.iad.solarclean.Main --gui --env DESERT --drones 5 --strategy CNP --supervisor MOCK
 * </pre>
 */
public final class Main {

    private Main() { }

    public static void main(String[] args) throws Exception {
        SimConfig cfg = SimConfig.parse(args);
        EventLog.setVerbose(cfg.verbose);
        if (cfg.testLlm) {
            isi.iad.solarclean.llm.LlmSmokeTest.run(cfg);
            return;
        }
        System.out.println("SolarClean-MAS — " + cfg);

        Runtime rt = Runtime.instance();
        rt.setCloseVM(true);
        Profile p = new ProfileImpl();
        p.setParameter(Profile.MAIN_HOST, "localhost");
        p.setParameter(Profile.LOCAL_PORT, String.valueOf(cfg.port));
        p.setParameter(Profile.NO_MTP, "true");
        p.setParameter(Profile.PLATFORM_ID, "SolarClean");
        if (cfg.rma) p.setParameter(Profile.GUI, "true");
        AgentContainer main = rt.createMainContainer(p);

        Object[] a = {cfg};
        start(main, "env", "isi.iad.solarclean.agents.EnvironmentAgent", a);
        start(main, "weather", "isi.iad.solarclean.agents.WeatherAgent", a);
        start(main, "coordinator", "isi.iad.solarclean.agents.CoordinatorAgent", a);
        for (String z : FarmMap.ZONES) {
            start(main, "sensor-" + z, "isi.iad.solarclean.agents.ZoneSensorAgent", new Object[]{cfg, z});
        }
        for (int i = 0; i < 2; i++) {
            start(main, "dock" + (i + 1), "isi.iad.solarclean.agents.DockStationAgent", new Object[]{cfg, i});
        }
        if (cfg.supervisor != SimConfig.SupervisorMode.NONE) {
            if (cfg.architecture == SimConfig.Architecture.DECENTRAL) {
                // architecture agentique décentralisée : un chef de zone LLM par zone
                for (String z : FarmMap.ZONES) {
                    start(main, "chef-" + z, "isi.iad.solarclean.agents.ZoneManagerAgent", new Object[]{cfg, z});
                }
            } else {
                start(main, "supervisor", "isi.iad.solarclean.agents.SupervisorAgent", a);
            }
        }
        if (cfg.gui) start(main, "monitor", "isi.iad.solarclean.agents.MonitorAgent", a);
        if (cfg.web || cfg.record != null) start(main, "viewer3d", "isi.iad.solarclean.agents.Viewer3DAgent", a);
        for (int i = 0; i < cfg.drones; i++) {
            start(main, "drone" + (i + 1), "isi.iad.solarclean.agents.DroneAgent", new Object[]{cfg, i});
        }
        if (cfg.sniffer) {
            main.createNewAgent("sniffer", "jade.tools.sniffer.Sniffer",
                    new Object[]{"coordinator;drone1;drone2;dock1;supervisor;sensor-NO"}).start();
        }
    }

    private static void start(AgentContainer c, String name, String cls, Object[] args) throws Exception {
        AgentController ac = c.createNewAgent(name, cls, args);
        ac.start();
    }
}
