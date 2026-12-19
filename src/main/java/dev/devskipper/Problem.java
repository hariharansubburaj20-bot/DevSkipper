package dev.devskipper;

/** Only deliberately safe messages reach the terminal. */
final class Problem extends RuntimeException {
    Problem(String message) { super(message); }
}
