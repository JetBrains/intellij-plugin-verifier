package com.jetbrains.plugin.structure.intellij.extractor

import com.jetbrains.plugin.structure.base.utils.inputStream
import com.jetbrains.plugin.structure.intellij.beans.ModuleBean
import java.io.StringReader
import java.nio.file.Path
import jakarta.xml.bind.JAXBContext
import jakarta.xml.bind.JAXBException
import jakarta.xml.bind.Unmarshaller

object ModuleUnmarshaller {
  private val jaxbContext by lazy {
    /**
     * Explicitly specify class loader for loading implementation classes.
     *
     * It is necessary for applications that have complex hierarchy of class loaders.
     * If we don't specify the class loader, a thread's context class loader would be used,
     * which may not found necessary classes in some scenarios.
     *
     * JAXB has only this option to pass class loader. Resource file 'jaxb.index' is used
     * to specify top-level classes.
     */
    JAXBContext.newInstance("com.jetbrains.plugin.structure.intellij.beans", ModuleUnmarshaller.javaClass.classLoader)
  }

  @Throws(JAXBException::class)
  fun unmarshall(path: Path): ModuleBean {
    path.inputStream().use {
      return unmarshaller.unmarshal(it) as ModuleBean
    }
  }

  @Throws(JAXBException::class)
  fun unmarshall(xmlContent: String): ModuleBean {
    StringReader(xmlContent).use {
      return unmarshaller.unmarshal(it) as ModuleBean
    }
  }

  /**
   * One unmarshaller per thread, reused across calls.
   *
   * An unmarshaller is not thread-safe, but can be reused sequentially. Reusing it avoids setting up a new SAX parser
   * for every module descriptor; JAXB keeps the parser it created for the first call. No listener, schema or event
   * handler is set, so no state carries over between calls.
   */
  private val threadUnmarshaller = ThreadLocal.withInitial { jaxbContext.createUnmarshaller() }

  private val unmarshaller: Unmarshaller
    @Throws(JAXBException::class)
    get() = threadUnmarshaller.get()
}