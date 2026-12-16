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

import org.traccar.model.Command;

import java.util.regex.Pattern;

/**
 * Para qué sirve un comando guardado en los botones de la tarjeta del vehículo (motor y puertas). El corte de
 * motor tiene tipo propio en algunos GPS; en los demás, y siempre en las puertas, es un comando personalizado y
 * solo el nombre que le puso la administración dice qué hace («Bloquear motor (TK)», «Cierre de puertas»).
 */
public enum QuickCommand {

    ENGINE_STOP, ENGINE_RESUME, DOORS_OPEN, DOORS_CLOSE;

    private static final Pattern DOORS = pattern("puerta|door");
    // Lo de abrir se mira antes: «desbloquear» contiene «bloquear».
    private static final Pattern OPEN = pattern("apertura|abrir|abre|desbloque|unlock|open");
    private static final Pattern CLOSE = pattern("cierre|cerrar|cierra|bloque|lock|close");
    private static final Pattern ENGINE = pattern("motor|engine|corte de corriente");
    private static final Pattern RESUME = pattern("desbloque|reanudar|restaurar|unblock|resume|unlock");
    private static final Pattern STOP = pattern("bloque|corte|apagar|block|stop|lock");

    private static Pattern pattern(String value) {
        return Pattern.compile(value, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /** null si no es ni de motor ni de puertas. */
    public static QuickCommand of(String type, String description) {
        if (Command.TYPE_ENGINE_STOP.equals(type)) {
            return ENGINE_STOP;
        }
        if (Command.TYPE_ENGINE_RESUME.equals(type)) {
            return ENGINE_RESUME;
        }
        if (description == null
                || !Command.TYPE_CUSTOM.equals(type) && !Command.TYPE_OUTPUT_CONTROL.equals(type)) {
            return null;
        }
        if (DOORS.matcher(description).find()) {
            if (OPEN.matcher(description).find()) {
                return DOORS_OPEN;
            }
            return CLOSE.matcher(description).find() ? DOORS_CLOSE : null;
        }
        if (ENGINE.matcher(description).find()) {
            if (RESUME.matcher(description).find()) {
                return ENGINE_RESUME;
            }
            return STOP.matcher(description).find() ? ENGINE_STOP : null;
        }
        return null;
    }

}
