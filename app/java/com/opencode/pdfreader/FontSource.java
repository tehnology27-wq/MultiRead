package com.opencode.pdfreader;

import java.io.IOException;
import java.io.InputStream;

/** Supplies the embedded TrueType fonts used for converted documents. */
interface FontSource {
    InputStream open(String name) throws IOException;
}
