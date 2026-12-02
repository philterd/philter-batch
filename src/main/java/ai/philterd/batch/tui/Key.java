/*
 * Copyright 2026 Philterd, LLC @ https://www.philterd.ai
 */
package ai.philterd.batch.tui;

/**
 * A key the terminal UI reacts to.
 * @param type What was pressed.
 * @param c The character, for {@link Type#CHAR}.
 */
public record Key(Type type, char c) {

    /** The keys, beyond printable characters. */
    public enum Type { CHAR, UP, DOWN, LEFT, RIGHT, PAGE_UP, PAGE_DOWN, HOME, END, ENTER, ESCAPE, BACKSPACE, INTERRUPT,
        END_OF_INPUT, NONE }

    public static final Key NONE = new Key(Type.NONE, '\0');

    public static Key of(final Type type) {
        return new Key(type, '\0');
    }

    public static Key of(final char c) {
        return new Key(Type.CHAR, c);
    }

    /** Whether this is the character {@code c}. */
    public boolean is(final char c) {
        return type == Type.CHAR && this.c == c;
    }

}
