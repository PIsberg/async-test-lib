/**
 * Two coroutines on one thread, in a named module (#1572). Open, so the library, a named module here
 * too, can call the test methods surefire patches in.
 */
open module com.example.kotlinmodule {
    requires kotlin.stdlib;
    requires kotlinx.coroutines.core;
    requires se.deversity.asynctest;
}
