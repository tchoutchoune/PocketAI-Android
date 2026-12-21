package com.arm.aichat

import java.io.IOException

/** Weights loaded, but no usable inference context could be prepared. */
class ModelContextException : IOException("Le moteur n’a pas pu préparer un contexte utilisable.")
