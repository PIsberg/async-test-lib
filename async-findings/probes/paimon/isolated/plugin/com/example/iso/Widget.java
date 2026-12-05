package com.example.iso;

/** A plugin class: a getter and a setter, which the agent weaves with no options at all. */
public class Widget implements Runnable {
    private int n;

    public int getN() {
        return n;
    }

    public void setN(int value) {
        n = value;
    }

    @Override
    public void run() {
        setN(getN() + 1);
        System.out.println("Widget ran, n=" + getN());
    }
}
