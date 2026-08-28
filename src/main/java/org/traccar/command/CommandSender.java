package org.traccar.command;

import java.util.Collection;
import org.traccar.model.Command;
import org.traccar.model.Device;

public interface CommandSender {
    Collection<String> getSupportedCommands();
    void sendCommand(Device device, Command command) throws Exception;
}
