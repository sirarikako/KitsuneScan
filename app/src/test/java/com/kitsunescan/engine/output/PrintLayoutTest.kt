package com.kitsunescan.engine.output

import org.junit.Assert.*
import org.junit.Test

class PrintLayoutTest {
    @Test fun paperStandardsAreDistinct(){
        assertEquals(MmSize(182.0,257.0),Paper.JIS_B5.mm)
        assertEquals(MmSize(176.0,250.0),Paper.ISO_B5.mm)
        assertEquals(MmSize(297.0,210.0),Paper.A4.mm.landscape())
        assertEquals(72.0,PrintLayout.points(25.4),1e-9)
        assertEquals(100.0,PrintLayout.millimeters(PrintLayout.points(100.0)),1e-9)
    }
    @Test fun originalPreservesMillimetersAndRejectsSmallPaper(){
        val actual=MmSize(210.0,297.0)
        val rules=LayoutRules(paper=Paper.A3.mm,mode=PrintMode.ORIGINAL_SIZE)
        val p=PrintLayout.solve(rules,2100,2970,actual)
        assertEquals(210.0,p.image.width,1e-8);assertEquals(297.0,p.image.height,1e-8)
        assertEquals(43.5,p.image.left,1e-8)
        reject(LayoutProblem.TOO_LARGE){PrintLayout.solve(rules.copy(paper=Paper.A4.mm),2100,2970,actual)}
        reject(LayoutProblem.UNKNOWN_SIZE){PrintLayout.solve(rules,2100,2970,null)}
    }
    @Test fun customDoesNotSilentlyStretchOrShrink(){
        val r=LayoutRules(mode=PrintMode.CUSTOM_SIZE,custom=MmSize(100.0,100.0))
        reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(r,200,400,null)}
        val p=PrintLayout.solve(r.copy(keepAspect=false),200,400,null)
        assertEquals(100.0,p.image.width,1e-8);assertEquals(100.0,p.image.height,1e-8)
        reject(LayoutProblem.TOO_LARGE){PrintLayout.solve(r.copy(keepAspect=false,custom=MmSize(201.0,100.0)),200,400,null)}
    }
    @Test fun printerMarginsCanBlockStrictLayout(){
        val r=LayoutRules(mode=PrintMode.CUSTOM_SIZE,custom=MmSize(190.0,95.0))
        val p=PrintLayout.solve(r,200,100,null)
        assertEquals(190.0,p.image.width,1e-8)
        reject(LayoutProblem.TOO_LARGE){PrintLayout.solve(r,200,100,null,Margins(12.0,0.0,12.0,0.0))}
        reject(LayoutProblem.MARGINS){PrintLayout.solve(r.copy(margins=Margins(120.0,5.0,120.0,5.0)),200,100,null)}
    }
    @Test fun fitAndFillUseSameSafeAreaButDifferentClip(){
        val fit=PrintLayout.solve(LayoutRules(),100,100,null)
        assertEquals(200.0,fit.image.width,1e-8);assertEquals(200.0,fit.image.height,1e-8);assertFalse(fit.clip)
        val fill=PrintLayout.solve(LayoutRules(mode=PrintMode.FILL,horizontal=0.0,vertical=1.0),100,100,null)
        assertEquals(287.0,fill.image.width,1e-8);assertEquals(287.0,fill.image.height,1e-8);assertTrue(fill.clip)
        assertEquals(5.0,fill.image.left,1e-8)
        assertEquals(292.0,fill.image.bottom,1e-8)
    }
    private fun reject(expected:LayoutProblem,action:()->Unit){
        try{action();fail("Expected "+expected)}catch(e:LayoutException){assertEquals(expected,e.problem)}
    }
    @Test fun orientationFollowsEachPage(){
        val a4=Paper.A4.mm
        assertEquals(a4,SizeOrientation.matching(a4,2100,2970))
        assertEquals(a4.landscape(),SizeOrientation.matching(a4,2970,2100))
        assertEquals(a4,SizeOrientation.matching(a4.landscape(),2100,2970))
        assertEquals(a4,SizeOrientation.matching(a4,1000,1005)) // near-square keeps the entered size
        assertEquals(MmSize(100.0,100.0),SizeOrientation.matching(MmSize(100.0,100.0),300,200))
    }
    @Test fun mismatchCarriesRatiosAndSwapHint(){
        val r=LayoutRules(mode=PrintMode.CUSTOM_SIZE,custom=MmSize(297.0,210.0))
        val e=try{PrintLayout.solve(r,2100,2970,null);null}catch(e:LayoutException){e}
        checkNotNull(e);assertEquals(LayoutProblem.ASPECT_MISMATCH,e.problem)
        assertEquals(2100.0/2970,e.pixelAspect!!,1e-9);assertEquals(297.0/210,e.targetAspect!!,1e-9)
        assertTrue(e.swapExplains)
        assertTrue(SizeOrientation.swapExplains(r.custom,2100,2970))
        val off=try{PrintLayout.solve(r.copy(custom=MmSize(100.0,300.0)),200,100,null);null}catch(e:LayoutException){e}
        assertFalse(checkNotNull(off).swapExplains)
        assertEquals(1.0/3/2-1,off.deviation!!,1e-9)
    }
    @Test fun trustedOriginalAbsorbsSmallEstimationError(){
        val r=LayoutRules(paper=Paper.A3.mm,mode=PrintMode.ORIGINAL_SIZE)
        val a4=MmSize(210.0,297.0)
        // Pixel ratio 0.7 vs A4 0.7071 → +1.0 %.
        val trusted=PrintLayout.solve(r,2100,3000,a4,trustedOriginal=true)
        assertEquals(210.0,trusted.image.width,1e-8);assertEquals(297.0,trusted.image.height,1e-8)
        assertEquals(a4.aspect/(2100.0/3000)-1.0,trusted.correction!!,1e-9)
        reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(r,2100,3000,a4)} // inherited default stays strict
        // 10 % off is beyond the correction limit even when confirmed.
        reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(r,2100,3300,a4,trustedOriginal=true)}
        assertNull(PrintLayout.solve(r,2100,2970,a4,trustedOriginal=true).correction)
    }
    @Test fun customBasisDerivesEachPageWithoutMismatch(){
        val r=LayoutRules(paper=Paper.A3.mm,mode=PrintMode.CUSTOM_SIZE,basis=CustomBasis.LONG_EDGE,length=150.0)
        val portrait=PrintLayout.solve(r,2000,3000,null).image
        assertEquals(150.0,portrait.height,1e-8);assertEquals(100.0,portrait.width,1e-8)
        val landscape=PrintLayout.solve(r,3000,2000,null).image
        assertEquals(150.0,landscape.width,1e-8);assertEquals(100.0,landscape.height,1e-8)
        val w=PrintLayout.solve(r.copy(basis=CustomBasis.WIDTH,length=80.0),2000,3000,null).image
        assertEquals(80.0,w.width,1e-8);assertEquals(120.0,w.height,1e-8)
        val h=PrintLayout.solve(r.copy(basis=CustomBasis.HEIGHT,length=90.0),2000,3000,null).image
        assertEquals(60.0,h.width,1e-8);assertEquals(90.0,h.height,1e-8)
        // Strict: never shrinks to fit.
        reject(LayoutProblem.TOO_LARGE){PrintLayout.solve(r.copy(paper=Paper.A4.mm,length=400.0),2000,3000,null)}
        // Extreme ratios leave the supported range rather than crash.
        reject(LayoutProblem.TOO_LARGE){PrintLayout.solve(r.copy(length=1500.0),1000,100000,null)}
    }
}
