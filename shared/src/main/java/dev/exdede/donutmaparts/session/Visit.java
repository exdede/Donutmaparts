package dev.exdede.donutmaparts.session;

/** One stay on one server: its number, and how far the login to the wall got. */
public record Visit(int number, Login login) {
    public enum Login {
        /** Not DonutSMP, capturing off, or the login failed or was refused. */
        NONE,
        /** Asked, or waiting for the next try because the wall was busy. */
        RUNNING,
        DONE
    }
}
