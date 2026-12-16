/*
 * Copyright 2026 Telconhn
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.helper;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

public class QuickCommandTest {

    @Test
    public void testClassify() {
        assertEquals(QuickCommand.ENGINE_STOP, QuickCommand.of("engineStop", null));
        assertEquals(QuickCommand.ENGINE_RESUME, QuickCommand.of("engineResume", "Desbloquear motor (ST)"));
        assertEquals(QuickCommand.ENGINE_STOP, QuickCommand.of("custom", "Bloquear motor (TK)"));
        assertEquals(QuickCommand.ENGINE_RESUME, QuickCommand.of("custom", "Desbloquear motor (TK)"));
        assertEquals(QuickCommand.DOORS_OPEN, QuickCommand.of("custom", "Apertura de puertas"));
        assertEquals(QuickCommand.DOORS_CLOSE, QuickCommand.of("custom", "Cierre de puertas"));
        assertEquals(QuickCommand.DOORS_OPEN, QuickCommand.of("custom", "Desbloquear puertas"));
        assertNull(QuickCommand.of("custom", "Limite de velocidad TK"));
        assertNull(QuickCommand.of("custom", "Ignition off=GPS off (iStartek)"));
        assertNull(QuickCommand.of("custom", null));
        assertNull(QuickCommand.of("rebootDevice", "Reiniciar motor"));
    }

}
