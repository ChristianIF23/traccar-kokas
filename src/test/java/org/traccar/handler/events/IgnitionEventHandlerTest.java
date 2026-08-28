package org.traccar.handler.events;

import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.traccar.BaseTest;
import org.traccar.model.Position;
import org.traccar.session.cache.CacheManager;

public class IgnitionEventHandlerTest extends BaseTest {

    @Test
    public void testIgnitionEventHandler() {

        IgnitionEventHandler ignitionEventHandler = new IgnitionEventHandler(mock(CacheManager.class));

        Position position = new Position();
        position.set(Position.KEY_IGNITION, true);
        position.setValid(true);
        ignitionEventHandler.analyzePosition(position, Assertions::assertNull);
    }

}
