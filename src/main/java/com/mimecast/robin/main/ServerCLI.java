package com.mimecast.robin.main;

import com.mimecast.robin.Main;

import javax.naming.ConfigurationException;

/**
 * Implementation of server CLI.
 *
 * @see Server
 */
public class ServerCLI {

    /**
     * Protected constructor.
     */
    private ServerCLI() {
        throw new IllegalStateException("Static class");
    }

    /**
     * Listener usage.
     */
    private static final String USAGE = Main.USAGE + " --server";

    /**
     * Listener description.
     */
    private static final String DESCRIPTION = "MTA server";

    /**
     * Constructs a new ServerCLI instance.
     *
     * @param main Main instance.
     */
    public static void main(Main main) {
        if (main.getArgs().length > 0) {
            // A server that fails to start exits: threads started before the failure would otherwise keep
            // the process running with nothing listening, so its supervisor would neither see nor restart it.
            try {
                Server.run(main.getArgs()[0]);
            } catch (ConfigurationException e) {
                main.log("Server error: " + e.getMessage());
                main.exit(1);
            } catch (RuntimeException | Error e) {
                main.log("Server error: " + e);
                // The trace goes to standard error, as logging may not be set up yet.
                e.printStackTrace();
                main.exit(1);
            }

        } else {
            main.log(USAGE);
            main.log(" " + DESCRIPTION);
            main.log("");
            main.log("usage:");
            main.log(" Path to configuration directory");
            main.log("");
            main.log("example:");
            main.log(" " + USAGE + " config/");
        }
    }
}
