package android.content.res;

import java.io.IOException;
import java.io.InputStream;

/** Minimal stand-in: the off-device check feeds the parser bytes directly. */
public class AssetManager {
    public InputStream open(String name) throws IOException { throw new IOException("stub"); }
}