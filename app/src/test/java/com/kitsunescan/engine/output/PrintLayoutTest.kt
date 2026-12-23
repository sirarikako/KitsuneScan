package com.kitsunescan.engine.output

import org.junit.Assert.*
import org.junit.Test

class PrintLayoutTest {
    @Test fun automaticFitFillAndManualOrientation(){
        val auto=LayoutRules(autoOrientation=true)
        val fit=PrintLayout.solve(auto,400,300,null)
        assertTrue(fit.clockwise)
        assertEquals(200.0,fit.image.width,1e-8)
        assertTrue(fit.image.height>260.0)
        assertFalse(PrintLayout.solve(auto,300,400,null).clockwise)
        assertFalse(PrintLayout.solve(auto,101,100,null).clockwise)
        assertFalse(PrintLayout.solve(LayoutRules(),400,300,null).clockwise)
        val fill=PrintLayout.solve(auto.copy(mode=PrintMode.FILL),400,300,null)
        assertTrue(fill.clockwise && fill.clip)
        assertEquals(287.0,fill.image.height,1e-8)
        assertTrue(fill.image.width<216.0)
        val system=Margins(0.0,70.0,0.0,70.0)
        assertFalse(PrintLayout.solve(auto,400,300,null,system).clockwise)
    }

    @Test fun strictRotationPreservesSourceDimensionsAndOverflowChecks(){
        val auto=LayoutRules(mode=PrintMode.ORIGINAL_SIZE,autoOrientation=true)
        val size=Paper.A4.mm.landscape()
        val p=PrintLayout.solve(auto,2970,2100,size)
        assertTrue(p.clockwise)
        assertEquals(MmRect(0.0,0.0,210.0,297.0),p.image)
        assertFalse(p.clip)
        reject(LayoutProblem.PAPER_OVERFLOW){PrintLayout.solve(auto.copy(autoOrientation=false),2970,2100,size)}
        reject(LayoutProblem.PAPER_OVERFLOW){PrintLayout.solve(auto,420,297,Paper.A3.mm.landscape())}
        val custom=auto.copy(mode=PrintMode.CUSTOM_SIZE,basis=CustomBasis.WIDTH,length=240.0,
            margins=Margins(8.0,10.0,12.0,15.0),horizontal=0.0,vertical=0.0)
        val result=PrintLayout.solve(custom,400,300,null)
        assertEquals(MmRect(8.0,10.0,188.0,250.0),result.image)
        val upright=result.upright(custom.paper)
        assertFalse(upright.clockwise)
        assertEquals(MmRect(10.0,22.0,250.0,202.0),upright.image)
        assertEquals(MmRect(10.0,12.0,282.0,202.0),upright.safe)
        reject(LayoutProblem.TOO_LARGE){PrintLayout.solve(custom.copy(length=300.0),400,300,null)}
    }

    @Test fun cellsUseTheirOwnShape(){
        for(count in listOf(PagesPerSheet.TWO,PagesPerSheet.FOUR)){
            val rules=LayoutRules(autoOrientation=true,perSheet=count)
            val cell=SheetLayout.grid(rules).rects.last()
            assertEquals(count==PagesPerSheet.FOUR,PrintLayout.solve(rules,400,300,null,region=cell).clockwise)
            assertEquals(count==PagesPerSheet.TWO,PrintLayout.solve(rules,300,400,null,region=cell).clockwise)
        }
    }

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
        val same=PrintLayout.solve(rules.copy(paper=Paper.A4.mm),2100,2970,actual,Margins(3.0,2.0,8.0,6.0))
        assertEquals(MmRect(0.0,0.0,210.0,297.0),same.image)
        assertFalse(same.clip)
        reject(LayoutProblem.PAPER_OVERFLOW){PrintLayout.solve(rules.copy(paper=Paper.A5.mm),2100,2970,actual)}
        reject(LayoutProblem.UNKNOWN_SIZE){PrintLayout.solve(rules,2100,2970,null)}
    }
    @Test fun oneUpPositionAndCropAreIndependentOfPrinterMargins(){
        val rules=LayoutRules(mode=PrintMode.ORIGINAL_SIZE,margins=Margins(12.0,6.0,8.0,10.0))
        val printer=Margins(9.0,2.0,5.0,4.0)
        val small=PrintLayout.solve(rules,1480,2100,Paper.A5.mm,printer)
        assertEquals(MmRect(31.0,43.5,179.0,253.5),small.image)
        val large=PrintLayout.solve(rules,2970,4200,Paper.A3.mm,printer,allowPaperCrop=true)
        assertTrue(large.clip)
        assertEquals(MmRect(-43.5,-61.5,253.5,358.5),large.image)
        assertEquals(MmRect(0.0,0.0,210.0,297.0),large.safe)
        val aligned=PrintLayout.solve(rules.copy(horizontal=0.0,vertical=1.0),2970,4200,Paper.A3.mm,allowPaperCrop=true)
        assertEquals(MmRect(0.0,-123.0,297.0,297.0),aligned.image)
        reject(LayoutProblem.MARGINS){PrintLayout.solve(rules,2100,2970,Paper.A4.mm,Margins(110.0,0.0,100.0,0.0))}
        reject(LayoutProblem.TOO_LARGE){PrintLayout.solve(rules,2100,2970,Paper.A4.mm,region=MmRect(0.0,0.0,100.0,150.0),allowPaperCrop=true)}
        reject(LayoutProblem.TOO_LARGE){PrintLayout.solve(rules.copy(mode=PrintMode.CUSTOM_SIZE,custom=Paper.A4.mm),2100,2970,null,allowPaperCrop=true)}
    }

    @Test fun oneUpFitsInsideOriginalWithoutStretchingOrFittingToPaper(){
        val r=LayoutRules(mode=PrintMode.ORIGINAL_SIZE,keepAspect=false)
        for(trusted in listOf(false,true)){
            val p=PrintLayout.solve(r,1536,2048,Paper.A4.mm,trustedOriginal=trusted)
            assertEquals(MmRect(0.0,8.5,210.0,288.5),p.image)
            assertNull(p.correction)
            assertFalse(p.clip)
            assertEquals(209.0,PrintLayout.solve(r,2090,2970,Paper.A4.mm,trustedOriginal=trusted).image.width,1e-8)
            assertEquals(210.0,PrintLayout.solve(r,3000,3000,Paper.A4.mm,trustedOriginal=trusted).image.height,1e-8)
        }
        reject(LayoutProblem.PAPER_OVERFLOW){PrintLayout.solve(r,1536,2048,Paper.A3.mm)}
        val cropped=PrintLayout.solve(r,1536,2048,Paper.A3.mm,allowPaperCrop=true)
        assertTrue(cropped.clip)
        assertEquals(297.0,cropped.image.width,1e-8)
        assertEquals(396.0,cropped.image.height,1e-8)
    }

    @Test fun onlyMissingSizesUseFitAfterConsent(){
        val rules=LayoutRules(mode=PrintMode.ORIGINAL_SIZE,keepAspect=false,horizontal=0.0)
        val row=com.kitsunescan.core.data.PageRow("p","d",0,"a")
        val rev=com.kitsunescan.core.data.EditRevisionRow("r","p","g",null,null,null,0)
        val geo=com.kitsunescan.core.data.GeometryRow("g","p",1536,2048,"{}",null,null,"UNKNOWN")
        val snapshot=com.kitsunescan.core.data.RenderSnapshot(row,rev,geo,null,null,null)
        val missing=OutputPage(snapshot,rules)
        reject(LayoutProblem.UNKNOWN_SIZE){missing.placement()}
        val known=snapshot.copy(geometry=geo.copy(physicalWidthMm=210.0,physicalHeightMm=297.0,physicalSource="PDF"))
        val pages=listOf(OutputPage(known,rules,allowFitMissing=true),missing.copy(allowFitMissing=true))
        val system=Margins(12.0,2.0,7.0,6.0)
        assertEquals(MmRect(0.0,8.5,210.0,288.5),SheetLayout.placement(pages,0,system).image)
        assertEquals(PrintLayout.solve(rules.copy(mode=PrintMode.FIT,keepAspect=true),1536,2048,null,system),
            SheetLayout.placement(pages,1,system))
        assertNull(pages[1].snapshot.geometry.physicalWidthMm)
        reject(LayoutProblem.UNKNOWN_SIZE){pages[1].copy(rules=rules.copy(perSheet=PagesPerSheet.TWO)).placement()}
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
        val r=LayoutRules(paper=Paper.A3.mm,mode=PrintMode.ORIGINAL_SIZE,perSheet=PagesPerSheet.TWO)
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
    @Test fun trustedAndStrictToleranceBoundariesHandleFloatingPointDrift(){
        val orig=LayoutRules(paper=Paper.A3.mm,mode=PrintMode.ORIGINAL_SIZE,perSheet=PagesPerSheet.TWO)
        val customBoth=LayoutRules(paper=Paper.A3.mm,mode=PrintMode.CUSTOM_SIZE,basis=CustomBasis.BOTH)

        // Exact ±5% repro cases where IEEE-754 produces |dev| = 0.050000000000000044.
        for(size in listOf(MmSize(105.0,100.0),MmSize(95.0,100.0))){
            val expected=SizeOrientation.deviation(size,1000,1000)
            val trusted=PrintLayout.solve(orig,1000,1000,size,trustedOriginal=true)
            assertEquals(expected,checkNotNull(trusted.correction),1e-12)
            reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(orig,1000,1000,size,trustedOriginal=false)}
            reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(customBoth.copy(custom=size),1000,1000,null)}
        }

        // Exact ±0.5% cases including combinations whose double arithmetic exceeds 0.005 slightly.
        val halfPercentCases=listOf(
            Triple(1000,1000,MmSize(100.5,100.0)),
            Triple(1000,1000,MmSize(99.5,100.0)),
            Triple(200,300,MmSize(100.5,150.0)),
            Triple(2100,2970,MmSize(208.95,297.0))
        )
        for((pw,ph,size) in halfPercentCases){
            assertNull(PrintLayout.solve(orig,pw,ph,size,trustedOriginal=true).correction)
            assertNull(PrintLayout.solve(orig,pw,ph,size,trustedOriginal=false).correction)
            assertNull(PrintLayout.solve(customBoth.copy(custom=size),pw,ph,null).correction)
            assertFalse(SizeOrientation.swapExplains(size,pw,ph))
        }

        // Slightly inside ±0.5%: normal output without correction in all strict modes.
        for(size in listOf(MmSize(100.4999,100.0),MmSize(99.5001,100.0))){
            assertNull(PrintLayout.solve(orig,1000,1000,size,trustedOriginal=true).correction)
            assertNull(PrintLayout.solve(orig,1000,1000,size,trustedOriginal=false).correction)
            assertNull(PrintLayout.solve(customBoth.copy(custom=size),1000,1000,null).correction)
        }

        // Slightly outside ±0.5%: trusted absorbs correction; USER_DEFAULT and CUSTOM_SIZE BOTH reject.
        for(size in listOf(MmSize(100.5001,100.0),MmSize(99.4999,100.0))){
            val expected=SizeOrientation.deviation(size,1000,1000)
            assertEquals(expected,checkNotNull(PrintLayout.solve(orig,1000,1000,size,trustedOriginal=true).correction),1e-12)
            reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(orig,1000,1000,size,trustedOriginal=false)}
            reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(customBoth.copy(custom=size),1000,1000,null)}
        }

        // Slightly inside ±5%: trusted absorbs correction.
        for(size in listOf(MmSize(104.9999,100.0),MmSize(95.0001,100.0))){
            val expected=SizeOrientation.deviation(size,1000,1000)
            assertEquals(expected,checkNotNull(PrintLayout.solve(orig,1000,1000,size,trustedOriginal=true).correction),1e-12)
        }

        // Slightly outside ±5% (including values that would round to ±5.0% for display): always rejected.
        for(size in listOf(MmSize(105.0001,100.0),MmSize(94.9999,100.0),MmSize(105.000001,100.0),MmSize(94.999999,100.0))){
            reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(orig,1000,1000,size,trustedOriginal=true)}
            reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(orig,1000,1000,size,trustedOriginal=false)}
            reject(LayoutProblem.ASPECT_MISMATCH){PrintLayout.solve(customBoth.copy(custom=size),1000,1000,null)}
        }
    }
    @Test fun pdfAndUserDefaultSourcesHonorBoundaryRules(){
        val rules=LayoutRules(paper=Paper.A3.mm,mode=PrintMode.ORIGINAL_SIZE,perSheet=PagesPerSheet.TWO)
        fun page(source:String,size:MmSize):OutputPage{
            val page=com.kitsunescan.core.data.PageRow("p","d",0,"a")
            val rev=com.kitsunescan.core.data.EditRevisionRow("r","p","g",null,null,null,0)
            val geo=com.kitsunescan.core.data.GeometryRow("g","p",1000,1000,"{}",size.width,size.height,source)
            return OutputPage(com.kitsunescan.core.data.RenderSnapshot(page,rev,geo,null,null,null),rules)
        }
        assertNull(page("PDF",MmSize(100.5,100.0)).placement().correction)
        assertEquals(0.05,checkNotNull(page("PDF",MmSize(105.0,100.0)).placement().correction),1e-12)
        assertEquals(-0.05,checkNotNull(page("PDF",MmSize(95.0,100.0)).placement().correction),1e-12)
        reject(LayoutProblem.ASPECT_MISMATCH){page("PDF",MmSize(105.0001,100.0)).placement()}
        assertNull(page("USER_DEFAULT",MmSize(100.5,100.0)).placement().correction)
        reject(LayoutProblem.ASPECT_MISMATCH){page("USER_DEFAULT",MmSize(100.5001,100.0)).placement()}
    }
    @Test fun swapExplainsMatchesToleranceAndCorrectionLimit(){
        val customBoth=LayoutRules(paper=Paper.A3.mm,mode=PrintMode.CUSTOM_SIZE,basis=CustomBasis.BOTH)
        fun mismatch(size:MmSize,pw:Int,ph:Int):LayoutException=
            try{PrintLayout.solve(customBoth.copy(custom=size),pw,ph,null);fail("Expected ASPECT_MISMATCH");throw AssertionError()}
            catch(e:LayoutException){assertEquals(LayoutProblem.ASPECT_MISMATCH,e.problem);e}

        // Swapping yields exact +5% and -5% deviation.
        for(size in listOf(MmSize(100.0,210.0),MmSize(100.0,190.0))){
            assertTrue(SizeOrientation.swapExplains(size,200,100))
            assertTrue(mismatch(size,200,100).swapExplains)
        }
        // Swapping yields slightly beyond ±5%.
        for(size in listOf(MmSize(100.0,210.0001),MmSize(100.0,189.9999))){
            assertFalse(SizeOrientation.swapExplains(size,200,100))
            assertFalse(mismatch(size,200,100).swapExplains)
        }
        // Equal sides never benefit from swapping.
        assertFalse(SizeOrientation.swapExplains(MmSize(100.0,100.0),1050,1000))
        assertFalse(mismatch(MmSize(100.0,100.0),1050,1000).swapExplains)
    }
}
