package com.example.agentfixture;

/** Declares nothing the pool calls, so the weaver has to walk past it (#1607). Never executed. */
public class DeepInheritedWaitMiddle extends DeepInheritedWaitBase {
}
